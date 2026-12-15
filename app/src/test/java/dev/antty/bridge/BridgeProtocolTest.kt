package dev.antty.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeProtocolTest {
    private fun pending(risk: ApprovalCenter.Risk = ApprovalCenter.Risk.HIGH) = ApprovalCenter.Pending(
        id = 12, sessionId = "s1", op = (SuFacade.parse(listOf("-c", "id; whoami")) as Parsed.Op).op,
        assessment = ApprovalCenter.Assessment(risk, "Run as root", "run_as_root"), createdAt = 0, timeoutSec = 120,
    )

    @Test fun pendingCarriesCodesAndEnglishText() {
        val r = Replies.pending(pending())
        assertEquals(BridgeProtocol.EXIT_PENDING, r.exit)
        assertEquals("high", r.risk)
        assertEquals("run_as_root", r.riskCode)
        val text = r.text!!
        assertTrue(text, "request #12" in text)
        assertTrue(text, "Action: su -c 'id; whoami'" in text)
        assertTrue(text, "Risk:   high (Run as root)" in text)
        assertTrue(text, "antty wait 12" in text)
    }

    @Test fun encodingIsVersionedAndOmitsNulls() {
        val line = BridgeProtocol.encode(Replies.done(3))
        assertEquals("""{"v":2,"status":"done","exit":3}""", line)
        assertFalse(line.contains('\n'))
        // 说明里的换行要转义，一条回复永远是一行
        assertFalse(BridgeProtocol.encode(Replies.pending(pending())).contains('\n'))
    }

    @Test fun deniedAndErrorsMapToExitCodes() {
        val d = Replies.denied(5, "user_denied")
        assertEquals(BridgeProtocol.EXIT_DENIED, d.exit)
        assertEquals("user_denied", d.reason)
        assertTrue(d.text!!.startsWith("[bridge] #5 denied: the user denied it"))
        assertEquals(BridgeProtocol.EXIT_DENIED, Replies.denied(5, "timeout").exit)
        assertEquals(BridgeProtocol.EXIT_USAGE, Replies.usage("su_args", "x").exit)
        assertEquals(BridgeProtocol.EXIT_UNAVAILABLE, Replies.unavailable("no_host_su", "x").exit)
        assertEquals(BridgeProtocol.EXIT_UNAVAILABLE, Replies.error("bad_token").exit)
        // waiting 只是中途的一行，没有退出码
        assertNull(Replies.waiting(pending()).exit)
    }

    @Test fun requestVersionDefaultsToOne() {
        assertEquals(1, BridgeProtocol.decode("""{"token":"t","method":"info"}""")!!.v)
        assertEquals(2, BridgeProtocol.decode("""{"v":2,"token":"t","method":"info","extra":1}""")!!.v)
        assertNull(BridgeProtocol.decode("not json"))
    }
}
