package site.varnir.sdk

import java.security.MessageDigest

/**
 * One entry node per shared stream, ported from `entry-node.ts`.
 *
 * When several transactions that write the SAME stream enter through
 * DIFFERENT nodes at once, none commits (each node locks the stream for its
 * own entry transaction and votes the others down). So every writer of a
 * tenant sends through the node chosen from one label (the tenant family's
 * root id), the same node on every gateway and SDK.
 *
 * The choice is rendezvous hashing over the POSITIONS of the configured
 * nodes, not their URLs, so the nodes must be listed in the same order
 * everywhere (node1, node2, node3, node4). The golden vectors in
 * `EntryNodeTest` are the same ones the TypeScript client and the minigate
 * check.
 */
object EntryNode {

    /** The label a tenant-scoped write is routed by: the tenant id, lower case. */
    fun tenantEntryLabel(tenantId: String): String = tenantId.lowercase()

    /**
     * [nodes] in rendezvous order for [label]: the first is the entry node and
     * each next one is where every writer goes when the ones before it are
     * unreachable. Score is sha256("<label>#<position>") as hex, highest
     * first, ties by position.
     */
    fun <T> order(nodes: List<T>, label: String): List<T> {
        val digest = MessageDigest.getInstance("SHA-256")
        return nodes.withIndex()
            .map { (i, node) ->
                Triple(i, node, digest.digest("$label#$i".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) })
            }
            .sortedWith(compareByDescending<Triple<Int, T, String>> { it.third }.thenBy { it.first })
            .map { it.second }
    }

    /** A refusal because the stream was locked by another transaction. */
    fun isLockRefusal(message: String): Boolean = Regex("Busy Locks|IBL01").containsMatchIn(message)

    /** The wait before retry [attempt] (1-based): doubling from [baseMs], jittered to 50-100%. */
    fun lockRetryDelayMs(attempt: Int, baseMs: Long, random: () -> Double): Long =
        Math.round(baseMs * Math.pow(2.0, (attempt - 1).toDouble()) * (0.5 + random() / 2))
}
