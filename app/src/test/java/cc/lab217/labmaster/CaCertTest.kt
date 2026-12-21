package cc.lab217.labmaster

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaCertTest {
    // Self-signed test CA (public certificate only; key was thrown away).
    // `openssl x509 -subject_hash_old` => a53eb581.
    private val pem = listOf(
        "-----BEGIN CERTIFICATE-----",
        "MIIDNDCCAhygAwIBAgIUN6zJNvqAqvuv2GagIvSa+Y7OXtEwDQYJKoZIhvcNAQEL",
        "BQAwOjEaMBgGA1UEAwwRTGFiTWFzdGVyIFRlc3QgQ0ExDzANBgNVBAoMBkxhYjIx",
        "NzELMAkGA1UECwwCUUEwHhcNMjYxMjIxMDQyNDIyWhcNMjcxMjIxMDQyNDIyWjA6",
        "MRowGAYDVQQDDBFMYWJNYXN0ZXIgVGVzdCBDQTEPMA0GA1UECgwGTGFiMjE3MQsw",
        "CQYDVQQLDAJRQTCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBAKqCHf0J",
        "naHbpg2gTIFne364TEFUhelVpvOaP0QiSFi+4yRKsg1MPmq/FLcXo4HRvHWP7Byc",
        "7GYKHUYMYfstzRrnExYy+cqrXyJhkP6wflXmH1zqf4w64N3Zj1G1ZEsaTZDZXG8k",
        "/3V19ewGD19szhQQrPRX5SSRJqFTw5AcDJ3DCu5IR3f9XmUEf0CmKSZb+8d3z2mD",
        "Xz+tFdDqmSF6N+bku96aYzN0PiFk8LGi1j9R3b6JOLN5xSRQ+M2l3NxhqNBdmJi9",
        "7UUSneoZc2OLLCwh8wi10/KoCVIXyS+gr6MElEJZqXbuW3Q5ruDZ7VS6+sK3SybS",
        "r+/87TxQb/c9HlECAwEAAaMyMDAwHQYDVR0OBBYEFD/nI3ddRc6SBQ5SBME4bJim",
        "lGIEMA8GA1UdEwEB/wQFMAMBAf8wDQYJKoZIhvcNAQELBQADggEBAKQn66TM+Do4",
        "Mv3buJCRIsuQiiYpN5iGNZyAdlwPgXbS/hBYRTsgTAYXMRQHRCKSFVU5h3JY9GCC",
        "+meiffjk3Svm9PnJ3KDvQzyWR/ogpcCmbLFvlGjClh+s9EjT+aIZ9fRDMOxmVRkA",
        "uoSItAlDEvAM3wZkUIN2eicw96QuDz/fZV8+UbVkAd0WA4JxXrOjhK5m59Fr4Nwk",
        "Mhp3pMUrCGytmuyM0LSA2PS0ZosAygF4vg+6gVVK1tfnHfRsmMpDtpbNokZV5uDk",
        "WaUANIjeQT5eu+Wn7s79ABtL3uCUOAAk8mmabtdDDjO97Kp2IF/CXiVnJi1h0cCv",
        "bYM6Ss6iVH8=",
        "-----END CERTIFICATE-----"
    ).joinToString("\n") + "\n"

    @Test
    fun computesTheOldSubjectHashAndroidExpects() {
        val parsed = CaCert.parse(pem.toByteArray())
        assertEquals("a53eb581.0", parsed.fileName)
        assertEquals("LabMaster Test CA", parsed.label)
        assertTrue(parsed.pem.startsWith("-----BEGIN CERTIFICATE-----"))
    }

    @Test
    fun acceptsDerAndProducesPem() {
        val der = Base64.getMimeDecoder().decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString(""))
        val parsed = CaCert.parse(der)
        assertEquals("a53eb581.0", parsed.fileName)
        assertTrue(parsed.pem.startsWith("-----BEGIN CERTIFICATE-----"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsGarbage() {
        CaCert.parse("hola mundo".toByteArray())
    }
}
