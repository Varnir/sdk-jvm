package site.varnir.sdk

import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Spec "Hostile replies" rule 2: at the per-node deadline the exchange is torn down (or the body is capped at 8 MB),
 * so a node that streams forever cannot grow memory or threads across repeated reads. The server here writes a
 * never-ending body and notes when a write fails, which is the moment the client's socket is gone.
 */
class NodeReadResourceTest {

    private val tenantId = "ab".repeat(32)

    /** Streams `[` then endless digits to every connection; counts connections opened and ones seen closed by the client. */
    private class EndlessServer : AutoCloseable {
        val server = ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        val opened = AtomicInteger()
        val closedByClient = AtomicInteger()

        init {
            Thread {
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (_: Exception) { break }
                    opened.incrementAndGet()
                    Thread { serve(s) }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true; start() }
        }

        private fun serve(s: Socket) {
            try {
                s.getInputStream().read(ByteArray(8192))
                val out = s.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\ncontent-type: application/json\r\n\r\n[".toByteArray())
                out.flush()
                val chunk = ByteArray(16 * 1024) { '1'.code.toByte() }
                while (true) { out.write(chunk); out.flush(); Thread.sleep(1) }
            } catch (_: Exception) {
                closedByClient.incrementAndGet()
            } finally {
                runCatching { s.close() }
            }
        }

        val port get() = server.localPort
        override fun close() { runCatching { server.close() } }
    }

    private fun threadCount() = Thread.getAllStackTraces().keys.count { it.isAlive }

    @Test
    fun `an endless body is cut off at the deadline and its connection is closed`() {
        EndlessServer().use { srv ->
            val url = "http://127.0.0.1:${srv.port}"
            val started = System.nanoTime()
            val results = NodeRead.readStreams(Transport(), listOf(url, url), listOf(tenantId), quorum = 2, timeoutMs = 300)
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(results.getValue(tenantId) is NodeReadResult.Failed)
            assertTrue(tookMs < 1500, "read took $tookMs ms against a 300 ms timeout")
            val until = System.currentTimeMillis() + 3000
            while (srv.closedByClient.get() < 2 && System.currentTimeMillis() < until) Thread.sleep(20)
            assertEquals(2, srv.opened.get(), "both requests reached the server")
            assertEquals(2, srv.closedByClient.get(), "the server saw both connections closed by the client")
        }
    }

    @Test
    fun `fifty back-to-back reads against an endless node leave no connections or threads behind`() {
        EndlessServer().use { srv ->
            val url = "http://127.0.0.1:${srv.port}"
            val transport = Transport()
            // Warm up so the shared HttpClient's own threads exist before the baseline.
            NodeRead.readStreams(transport, listOf(url, url), listOf(tenantId), quorum = 2, timeoutMs = 200)
            Thread.sleep(300)
            val baseThreads = threadCount()
            val rt = Runtime.getRuntime()
            System.gc()
            val baseMem = rt.totalMemory() - rt.freeMemory()
            val n = 50
            for (i in 1..n) {
                val started = System.nanoTime()
                val r = NodeRead.readStreams(transport, listOf(url, url), listOf(tenantId), quorum = 2, timeoutMs = 150)
                val tookMs = (System.nanoTime() - started) / 1_000_000
                assertTrue(r.getValue(tenantId) is NodeReadResult.Failed)
                assertTrue(tookMs < 1000, "read $i took $tookMs ms against a 150 ms timeout")
            }
            val until = System.currentTimeMillis() + 5000
            while (srv.closedByClient.get() < srv.opened.get() && System.currentTimeMillis() < until) Thread.sleep(20)
            assertEquals(srv.opened.get(), srv.closedByClient.get(), "every connection opened was closed by the client")
            Thread.sleep(300)
            val threads = threadCount()
            assertTrue(threads <= baseThreads + 10, "threads grew from $baseThreads to $threads over $n reads")
            System.gc()
            val mem = rt.totalMemory() - rt.freeMemory()
            assertTrue(mem - baseMem < 64L * 1024 * 1024, "heap grew by ${(mem - baseMem) / 1024} KiB over $n reads")
        }
    }

    @Test
    fun `the returned document carries the agreed double, not the first node's exact digits`() {
        fun reply(n: String) =
            """[{"_id":"$tenantId","_rev":"1-a","k":$n,"nested":[$n]},{"_id":"$tenantId:stream","_rev":"1-b","umid":"u"}]"""
        val t = FakeTransport { _, _ -> "{}" }
        t.streamHandler = { node, _ ->
            200 to reply(if (node.endsWith("n0")) "9007199254740993" else "9007199254740992")
        }
        val r = NodeRead.readStreams(t, listOf("http://n0", "http://n1", "http://n2"), listOf(tenantId), quorum = 2)
        val doc = (r.getValue(tenantId) as NodeReadResult.Ok).doc!!
        assertEquals("9007199254740992", doc.get("k").asBigDecimal.toPlainString())
        assertEquals(9007199254740992L, doc.get("k").asLong)
        assertEquals("9007199254740992", doc.getAsJsonArray("nested")[0].asBigDecimal.toPlainString())
    }

    // ---- Spec "Hostile replies" rule 8: parsed-size budget --------------------------------------------------

    /** Bytes allocated so far by every live thread (the reads run on pool threads), a stand-in for peak tree size. */
    private fun allocatedBytes(): Long {
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        return mx.getThreadAllocatedBytes(mx.allThreadIds).filter { it > 0 }.sum()
    }

    private fun serveBody(body: String, block: (String) -> Unit) {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.readBytes()
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try { block("http://127.0.0.1:${server.address.port}") } finally { server.stop(0) }
    }

    private fun assertOverBudgetIsNoAnswer(name: String, body: String) {
        assertTrue(body.length <= 8 * 1024 * 1024, "$name body must sit under the 8 MB cap, was ${body.length}")
        serveBody(body) { url ->
            val urls = listOf(url, url, url, url)
            System.gc()
            val before = allocatedBytes()
            val r = NodeRead.readStreams(Transport(), urls, listOf(tenantId), quorum = 2, timeoutMs = 20_000)
            val allocated = allocatedBytes() - before
            val failed = r.getValue(tenantId) as NodeReadResult.Failed
            assertTrue(failed.reason.contains("more than 1000000 values"), "$name: ${failed.reason}")
            // Four nodes x (the body as text, a few copies) is well under this; four built trees of a million-plus
            // values (Gson: tens of bytes each, boxed) would be several times over it.
            assertTrue(allocated < 600L * 1024 * 1024, "$name: allocated ${allocated / 1024 / 1024} MiB for 4 nodes")
        }
    }

    @Test
    fun `8 MB of ones is over the value budget and no answer`() =
        assertOverBudgetIsNoAnswer("ones", "[" + "1,".repeat(3_900_000) + "1]")

    @Test
    fun `8 MB of empty arrays is over the value budget and no answer`() =
        assertOverBudgetIsNoAnswer("empty arrays", "[" + "[],".repeat(2_600_000) + "[]]")

    @Test
    fun `600k tiny object keys are over the value budget and no answer`() {
        val sb = StringBuilder("[{")
        for (i in 0 until 600_000) { if (i > 0) sb.append(','); sb.append("\"k").append(i).append("\":1") }
        assertOverBudgetIsNoAnswer("tiny keys", sb.append("}]").toString())
    }

    @Test
    fun `an honest state of 200000 values is still agreed`() {
        val nums = (1..199_900).joinToString(",")
        val state = """{"_id":"$tenantId","_rev":"1-a","list":[$nums]}"""
        val body = """[$state,{"_id":"$tenantId:stream","_rev":"1-b","umid":"u"}]"""
        serveBody(body) { url ->
            val r = NodeRead.readStreams(Transport(), listOf(url, url, url, url), listOf(tenantId), quorum = 2, timeoutMs = 20_000)
            val ok = r.getValue(tenantId) as NodeReadResult.Ok
            assertEquals(199_900, ok.doc!!.getAsJsonArray("list").size())
        }
    }

    @Test
    fun `a body over 8 MB is no answer even when it arrives inside the deadline`() {
        val big = "[" + "1,".repeat(5_000_000) + "1]"
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.readBytes()
            val bytes = big.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val r = NodeRead.readStreams(Transport(), listOf(url, url), listOf(tenantId), quorum = 2, timeoutMs = 10_000)
            val failed = r.getValue(tenantId) as NodeReadResult.Failed
            assertTrue(failed.reason.contains("too large"), failed.reason)
        } finally {
            server.stop(0)
        }
    }
}
