package cc.iwakura.total3.posil

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApduGateTest {
    private fun hex(text: String): ByteArray {
        val clean = text.filterNot { it.isWhitespace() }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    // ISO 9564-1 format 2 block for PIN 1234: 24 12 34 FF FF FF FF FF.
    private val block = "241234FFFFFFFFFF"
    private val verifyPlain = hex("0020008008$block")

    @Test
    fun defaultAllowsOrdinaryCommands() {
        assertNull(Apdu.refusal(hex("00A4040000")))
        assertNull(Apdu.refusal(hex("00B0000000")))
        assertNull(Apdu.refusal(hex("80A8000002")))
    }

    @Test
    fun defaultRefusesPinCommands() {
        for (cmd in listOf(
            "0020008008$block", // VERIFY
            "0024008008$block", // CHANGE REFERENCE DATA
            "002C0000",         // RESET RETRY COUNTER
            "8020008008$block",
        )) {
            assertNotNull("PIN command $cmd must be refused", Apdu.refusal(hex(cmd)))
        }
    }

    @Test
    fun defaultRefusesAuthenticationAndCryptogramCommands() {
        assertNotNull(Apdu.refusal(hex("0088000004AABBCCDD"))) // INTERNAL AUTHENTICATE
        assertNotNull(Apdu.refusal(hex("00AE000000")))         // GENERATE AC
        assertNotNull(Apdu.refusal(hex("80AE000000")))
    }

    @Test
    fun refusesShortCommand() {
        assertNotNull(Apdu.refusal(byteArrayOf(0x00, 0x20, 0x00)))
    }

    @Test
    fun allowPinVerifyAdmitsOnlyPlaintextOfflineVerify() {
        assertNull(Apdu.refusal(verifyPlain, allowPinVerify = true))
        // The gate exception is only for VERIFY; ordinary commands are untouched.
        assertNull(Apdu.refusal(hex("00A4040000"), allowPinVerify = true))
    }

    @Test
    fun allowPinVerifyStillRefusesOtherVerifyForms() {
        val cases = mapOf(
            "CLA != 00" to "8020008008$block",
            "P1 != 00" to "0020018008$block",
            "P2 != 80" to "0020008808$block",
            "Lc != 08" to "0020008007$block",
            "too short" to "0020008008" + block.dropLast(2),
            "too long" to "0020008008${block}FF",
        )
        for ((why, cmd) in cases) {
            assertNotNull("$why must be refused even with allowPinVerify", Apdu.refusal(hex(cmd), allowPinVerify = true))
        }
    }

    @Test
    fun allowPinVerifyStillRefusesChangeResetAndCryptogramCommands() {
        assertNotNull(Apdu.refusal(hex("0024008008$block"), allowPinVerify = true))
        assertNotNull(Apdu.refusal(hex("002C0000"), allowPinVerify = true))
        assertNotNull(Apdu.refusal(hex("0088000004AABBCCDD"), allowPinVerify = true))
        assertNotNull(Apdu.refusal(hex("80AE000000"), allowPinVerify = true))
    }

    @Test
    fun plainVerifyMatchesPinBlockFormat2() {
        assertTrue(verifyPlain.contentEquals(Apdu.verifyPlain(Apdu.pinBlockFormat2("1234".toCharArray()))))
        assertNull(Apdu.refusal(Apdu.verifyPlain(Apdu.pinBlockFormat2("1234".toCharArray())), allowPinVerify = true))
    }
}
