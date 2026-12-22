package cc.iwakura.total3.posil

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PosilClientLabTest {
    private val expectedPedIds = setOf(
        63, 86,
        128, 129, 130, 131, 132, 133, 134, 135, 136, 137, 138, 139, 140, 141, 142, 143,
        144, 145, 146, 147, 148, 149,
        151, 152, 155, 157, 241,
        65528, 65529, 65530, 65531, 65533, 65534, 65535,
    )
    private val probeIds = listOf(64, 65, 67, 68, 69, 70, 71, 72, 73, 74, 75, 192, 193, 194, 195, 196, 197, 198, 199)

    // No relay behind these streams: the reader hits EOF and the client closes itself.
    private fun deadClient() = PosilClient(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream())

    @Test
    fun pedListCoversEveryDocumentedId() {
        assertTrue("PED_IDS missing ids: ${expectedPedIds - PosilClient.PED_IDS}", PosilClient.PED_IDS.containsAll(expectedPedIds))
    }

    @Test
    fun labRequestRefusesEveryPedId() {
        deadClient().use { client ->
            for (id in PosilClient.PED_IDS) {
                try {
                    client.labRequest(id, ByteArray(0), 20)
                    fail("PED id $id was sent by labRequest")
                } catch (e: PosilException) {
                    assertTrue("id $id should be REFUSED, got ${e.reason}", e.reason == PosilException.Reason.REFUSED)
                    assertTrue("unexpected message for $id: ${e.message}", e.message?.contains("PED/PIN/key") == true)
                }
            }
        }
    }

    @Test
    fun labRequestDoesNotRefuseProbeIdsAsPed() {
        deadClient().use { client ->
            for (id in probeIds) {
                try {
                    client.labRequest(id, ByteArray(0), 20)
                } catch (e: PosilException) {
                    assertNotEquals("probe id $id must not hit the PED gate", PosilException.Reason.REFUSED, e.reason)
                }
            }
        }
    }
}
