package cc.lab217.labmaster

import cc.iwakura.total3.posil.ParcelOut
import cc.iwakura.total3.posil.PosilClient
import cc.iwakura.total3.posil.PosilException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSafetyTest {
    // ---------------------------------------------------------------- whitelists

    @Test
    fun probeListIsExactlyTheReaderIds() {
        val expected = setOf(64, 65, 67, 68) + (69..75) + (192..199)
        assertEquals(expected, AgentService.PROBE_IDS)
    }

    @Test
    fun probeIdsAreNeverRefusedAsPed() {
        PosilClient(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream()).use { client ->
            for (id in AgentService.PROBE_IDS) {
                try {
                    client.labRequest(id, ByteArray(0), 20)
                } catch (e: PosilException) {
                    assertNotEquals("probe id $id must not hit the PED gate", PosilException.Reason.REFUSED, e.reason)
                }
            }
        }
    }

    // ---------------------------------------------------------------- sim cmd

    @Test
    fun simCmdAcceptsDocumentedCommands() {
        for (cmd in listOf("info", "dump", "aids 1234", "fs /3F00/7F20", "pin-status")) {
            assertTrue("$cmd should be valid", AgentService.validSimCmd(cmd))
        }
    }

    @Test
    fun simCmdRejectsShellAndOverlongInput() {
        assertFalse(AgentService.validSimCmd(""))
        assertFalse(AgentService.validSimCmd("info; ls"))
        assertFalse(AgentService.validSimCmd("info\nls"))
        assertFalse(AgentService.validSimCmd("`id`"))
        assertFalse(AgentService.validSimCmd("\$(id)"))
        assertFalse(AgentService.validSimCmd("a".repeat(201)))
        assertTrue(AgentService.validSimCmd("a".repeat(200)))
    }

    @Test
    fun rootdDownMessagePointsToTheRealDaemonCommand() {
        assertTrue(AgentService.ROOTD_DOWN.contains("cd /data/local/tmp/lab && ./labrootd"))
        assertFalse(AgentService.ROOTD_DOWN.contains("lab.sh"))
    }

    // ---------------------------------------------------------------- probe steps

    private fun step(json: String) = AgentService.parseProbeStep(JSONObject(json))

    @Test
    fun unknownStepFieldIsReportedInsteadOfSendingEmptyApdu() {
        val s = step("""{"cmd":65,"hex":"00A4"}""")
        assertEquals("unknown step field: hex (use bytes/ints/preint)", s.error)
    }

    @Test
    fun invalidHexBytesFailsOnlyThatStep() {
        for (bad in listOf("""{"cmd":65,"bytes":"zz"}""", """{"cmd":65,"bytes":"abc"}""")) {
            val s = step(bad)
            assertNotNull("$bad should fail", s.error)
            assertTrue("${s.error}", s.error!!.startsWith("bad step arguments"))
        }
    }

    @Test
    fun validStepFieldsBuildParcelArgs() {
        val s = step("""{"cmd":65,"bytes":"00A4","wait_ms":500,"timeout_ms":1000}""")
        assertNull(s.error)
        assertEquals(ParcelOut().bytes(byteArrayOf(0x00, 0xA4.toByte())).toByteArray().toList(), s.args.toList())
        assertEquals(500L, s.waitMs)
        assertEquals(1000L, s.timeoutMs)

        val p = step("""{"cmd":72,"preint":7,"ints":[1,2]}""")
        assertNull(p.error)
        assertEquals(ParcelOut().int(7).ints(1, 2).toByteArray().toList(), p.args.toList())
    }

    @Test
    fun probeStepPacksSeqInOrder() {
        val seq = step("""{"cmd":70,"seq":[{"i":1},{"i":5},{"b":"A1B2"},{"i":7}]}""")
        assertNull(seq.error)
        assertEquals(
            ParcelOut().int(1).int(5).bytes(byteArrayOf(0xA1.toByte(), 0xB2.toByte())).int(7).toByteArray().toList(),
            seq.args.toList(),
        )

        val intOnly = step("""{"cmd":70,"seq":[{"i":42}]}""")
        assertNull(intOnly.error)
        assertEquals(ParcelOut().int(42).toByteArray().toList(), intOnly.args.toList())

        val bytesOnly = step("""{"cmd":70,"seq":[{"b":"00FF"}]}""")
        assertNull(bytesOnly.error)
        assertEquals(ParcelOut().bytes(byteArrayOf(0x00, 0xFF.toByte())).toByteArray().toList(), bytesOnly.args.toList())

        for (bad in listOf(
            """{"cmd":70,"seq":[{"i":1},{"x":1}]}""",
            """{"cmd":70,"seq":[{"b":"ABC"}]}""",
        )) {
            val s = step(bad)
            assertNotNull("$bad should fail", s.error)
            assertTrue("${s.error}", s.error!!.startsWith("bad step arguments"))
        }
    }

    @Test
    fun stepWithoutArgsIsStillAllowed() {
        val s = step("""{"cmd":64}""")
        assertNull(s.error)
        assertEquals(0, s.args.size)
        assertEquals(0L, s.waitMs)
        assertEquals(5_000L, s.timeoutMs)
    }

    @Test
    fun waitMsIsBoundedToZeroThroughFiveSeconds() {
        assertNull(step("""{"cmd":64,"wait_ms":0}""").error)
        assertNull(step("""{"cmd":64,"wait_ms":5000}""").error)
        assertTrue(step("""{"cmd":64,"wait_ms":-1}""").error!!.startsWith("wait_ms out of range"))
        assertTrue(step("""{"cmd":64,"wait_ms":5001}""").error!!.startsWith("wait_ms out of range"))
    }

    @Test
    fun timeoutMsIsBoundedToOneHundredThroughTenThousand() {
        assertNull(step("""{"cmd":64,"timeout_ms":100}""").error)
        assertNull(step("""{"cmd":64,"timeout_ms":10000}""").error)
        assertTrue(step("""{"cmd":64,"timeout_ms":99}""").error!!.startsWith("timeout_ms out of range"))
        assertTrue(step("""{"cmd":64,"timeout_ms":10001}""").error!!.startsWith("timeout_ms out of range"))
    }

    // Keeps JSONArray import honest for a multi-step shape used by the op.
    @Test
    fun stepsArrayParsesIndependently() {
        val steps = JSONArray("""[{"cmd":65,"ints":[0]},{"cmd":65,"hex":"00"}]""")
        assertNull(AgentService.parseProbeStep(steps.getJSONObject(0)).error)
        assertEquals("unknown step field: hex (use bytes/ints/preint)", AgentService.parseProbeStep(steps.getJSONObject(1)).error)
    }
}
