package site.varnir.sdk

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * How [Transport] walks the gateways when one answers a 5xx, over real HTTP
 * to a loopback server (four "gateways" are four path prefixes on it).
 *
 * The gateway answers a fast 503 `{status: 503, error: "Store unavailable"}`
 * when its store fails. A GET must move on to the next gateway, never read
 * that body as the answer. A POST must never be sent again because of a
 * status: the gateway may have acted on it.
 */
class GatewayWalkTest {
    private lateinit var server: HttpServer
    private val hits = mutableListOf<String>()

    /** Per gateway (1-4): the status and body it answers. Unlisted gateways answer 200 [RECORD]. */
    private var answers: Map<Int, Pair<Int, String>> = emptyMap()

    private val gateways: List<String>
        get() = (1..4).map { "http://127.0.0.1:${server.address.port}/g$it" }

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val gateway = Regex("^/g(\\d)").find(path)!!.groupValues[1].toInt()
            synchronized(hits) { hits.add("${exchange.requestMethod} g$gateway") }
            exchange.requestBody.readBytes()
            val (status, body) = answers[gateway] ?: (200 to RECORD)
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    @Test
    fun `a GET that meets a 503 asks the next gateway and returns its record`() {
        answers = mapOf(1 to (503 to STORE_DOWN))
        val doc = Transport().gatewayGet(gateways, "/console/stream/X")
        assertEquals("X", doc.asJsonObject.get("_id").asString)
        assertEquals(listOf("GET g1", "GET g2"), hits)
    }

    @Test
    fun `a GET that meets a 503 on every gateway is NODE_UNREACHABLE, not an answer`() {
        answers = (1..4).associateWith { 503 to STORE_DOWN }
        val e = assertFailsWith<VarnirException> { Transport().gatewayGet(gateways, "/console/stream/X") }
        assertEquals(VarnirErrorCode.NODE_UNREACHABLE, e.code)
        assertEquals(listOf("GET g1", "GET g2", "GET g3", "GET g4"), hits)
    }

    @Test
    fun `a GET that meets a 4xx still reads it as the answer`() {
        answers = mapOf(1 to (404 to """{"error":"not found"}"""))
        val doc = Transport().gatewayGet(gateways, "/console/stream/X")
        assertEquals("not found", doc.asJsonObject.get("error").asString)
        assertEquals(listOf("GET g1"), hits)
    }

    @Test
    fun `getBalances reads the identity stream past a 503, not an empty balance`() {
        answers = mapOf(1 to (503 to STORE_DOWN))
        val client = VarnirClient(
            identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256",
            config = VarnirNetworks.get().copy(gateways = gateways),
        )
        val balances = client.getBalances()
        assertEquals(listOf("2500000"), balances.map { it.raw })
        assertEquals("GET g1", hits.first())
        assertEquals("GET g2", hits[1])
    }

    @Test
    fun `a POST that meets a 503 is never sent to another gateway`() {
        answers = mapOf(1 to (503 to STORE_DOWN))
        val answer = Transport().gatewayPost(gateways, "/order", """{"x":1}""")
        assertEquals("Store unavailable", answer.asJsonObject.get("error").asString)
        assertEquals(listOf("POST g1"), hits)
    }

    @Test
    fun `a ledger submit that meets a 503 is never sent to another node`() {
        answers = mapOf(1 to (503 to STORE_DOWN))
        assertFailsWith<VarnirException> { Transport().sendToAnyNode(gateways, """{"${'$'}tx":{}}""") }
        assertEquals(listOf("POST g1"), hits)
    }

    private companion object {
        const val STORE_DOWN = """{"status":503,"error":"Store unavailable"}"""
        const val RECORD = """{"_id":"X","layer2":{"TRX-NILE":{"#native":{"balance":"2500000"}}}}"""
    }
}
