package site.varnir.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `leaveTenant` behaviour the shared vectors cannot see (guardian recovery: RecoveryGuardianVectorTest).
 * (NOT PINNED by a vector; transcribed from `varnir-client.ts`.)
 */
class RecoveryTenantBehaviourTest {

    private val privateKey = "0xe01fea8a48e2854fdd0255c12b1d704967d9401f11c3f4980006ced8977574dc"
    private val identity = "3518a21e0e856e212dd79ab6e381d598388794c9b76f05258845fd2f07b4d256"
    private val other = "9a1d4c0f7b23e8d6a5c4b3920e1f8d7c6b5a49382716f0e9d8c7b6a5948372f1"
    private val config = VarnirNetworks.get()
    private val committed = """{"${'$'}umid":"umid-1","${'$'}summary":{"commit":1},"${'$'}streams":{"new":[]}}"""

    // -- leaveTenant ------------------------------------------------------------

    private fun tenantClient(t: Transport = ScriptedTransport(config.apiBaseUrl, ledger = listOf(committed))) =
        VarnirClient(
            identity = identity,
            config = config.copy(contracts = config.contracts + ("tenants" to "d".repeat(64))),
            privateKey = privateKey,
            transport = t,
        )

    @Test
    fun `leaveTenant validates the tenant id and refuses this identity`() {
        val t = ScriptedTransport(config.apiBaseUrl)
        val client = tenantClient(t)
        for (bad in listOf("ABC", "E".repeat(64), "e".repeat(63))) {
            assertEquals(VarnirErrorCode.VALIDATION, assertFailsWith<VarnirException> { client.leaveTenant(bad) }.code, bad)
        }
        val own = assertFailsWith<VarnirException> { client.leaveTenant(identity) }
        assertEquals(VarnirErrorCode.VALIDATION, own.code)
        assertTrue(own.message!!.contains("names this identity"))
        assertTrue(t.seen.isEmpty())
    }

    @Test
    fun `a committed leave with no umid is OUTCOME_UNKNOWN, and another rejection is still an error`() {
        val noUmid = tenantClient(ScriptedTransport(config.apiBaseUrl, ledger = listOf("""{"${'$'}summary":{"commit":1}}""")))
        assertEquals(VarnirErrorCode.OUTCOME_UNKNOWN, assertFailsWith<VarnirException> { noUmid.leaveTenant() }.code)

        val refused = tenantClient(
            ScriptedTransport(config.apiBaseUrl, ledger = listOf("""{"${'$'}summary":{"commit":0,"errors":["Varnir.Tenants: not today"]}}""")),
        )
        assertFailsWith<LedgerRejectionException> { refused.leaveTenant() }
    }
}
