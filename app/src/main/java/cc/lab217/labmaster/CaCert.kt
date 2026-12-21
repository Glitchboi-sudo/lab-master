package cc.lab217.labmaster

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * Turns a user-picked certificate file (PEM or DER) into what Android's system store expects:
 * a PEM file named "<subject_hash_old>.0". The hash is the one OpenSSL prints with
 * `x509 -subject_hash_old`, i.e. the first four bytes of MD5 over the DER-encoded subject name
 * read as a little-endian number. Android ignores CA files whose names do not match that pattern.
 */
object CaCert {
    data class Parsed(val fileName: String, val pem: String, val label: String)

    fun parse(input: ByteArray): Parsed {
        require(input.isNotEmpty()) { "archivo vacío" }
        val text = String(input, Charsets.ISO_8859_1)
        val der: ByteArray
        val pem: String
        if (text.contains("-----BEGIN CERTIFICATE-----")) {
            der = decodePem(text)
            pem = text.trim() + "\n"
        } else {
            der = input
            pem = toPem(der)
        }
        val cert = try {
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        } catch (e: Exception) {
            throw IllegalArgumentException("no es un certificado X.509 válido")
        }
        val subject = subjectTlv(der)
        val md5 = MessageDigest.getInstance("MD5").digest(subject)
        val hash = hex(md5[3]) + hex(md5[2]) + hex(md5[1]) + hex(md5[0])
        return Parsed("$hash.0", pem, labelOf(cert))
    }

    private fun hex(b: Byte): String = "%02x".format(b.toInt() and 0xff)

    private fun decodePem(text: String): ByteArray {
        val out = StringBuilder()
        var inside = false
        for (line in text.lineSequence()) {
            val l = line.trim()
            if (l.startsWith("-----BEGIN CERTIFICATE-----")) { inside = true; continue }
            if (l.startsWith("-----END CERTIFICATE-----")) { inside = false; break }
            if (inside) out.append(l)
        }
        require(out.isNotEmpty()) { "PEM sin bloque CERTIFICATE" }
        return Base64.getDecoder().decode(out.toString())
    }

    private fun toPem(der: ByteArray): String {
        val b64 = Base64.getEncoder().encodeToString(der)
        val sb = StringBuilder("-----BEGIN CERTIFICATE-----\n")
        var i = 0
        while (i < b64.length) {
            sb.append(b64, i, minOf(i + 64, b64.length)).append('\n')
            i += 64
        }
        return sb.append("-----END CERTIFICATE-----\n").toString()
    }

    private fun labelOf(cert: X509Certificate): String {
        val name = cert.subjectX500Principal.name
        val cn = Regex("CN=((?:\\\\.|[^,])+)").find(name)?.groupValues?.get(1)
        return (cn ?: name).replace("\\,", ",").replace("\\\\", "\\").take(72)
    }

    // ---- minimal DER walker: only enough to cut the subject Name out of an X.509 certificate ----

    private class Tlv(val tag: Int, val start: Int, val valueStart: Int, val end: Int)

    private fun tlv(der: ByteArray, offset: Int): Tlv {
        var p = offset
        val tag = der[p].toInt() and 0xff
        p++
        require(p < der.size) { "DER truncado" }
        var len = der[p].toInt() and 0xff
        p++
        if (len and 0x80 != 0) {
            val n = len and 0x7f
            require(n in 1..4 && p + n <= der.size) { "DER: longitud inválida" }
            len = 0
            for (k in 0 until n) len = (len shl 8) or (der[p + k].toInt() and 0xff)
            p += n
        }
        require(p + len <= der.size) { "DER truncado" }
        return Tlv(tag, offset, p, p + len)
    }

    private fun subjectTlv(der: ByteArray): ByteArray {
        val outer = tlv(der, 0)
        require(outer.tag == 0x30) { "no es una secuencia DER" }
        val tbs = tlv(der, outer.valueStart)
        require(tbs.tag == 0x30) { "tbsCertificate no es secuencia" }
        var p = tbs.valueStart
        var field = tlv(der, p)
        if (field.tag == 0xA0) { // [0] EXPLICIT version (v3); v1 certificates lack it
            p = field.end
        }
        // serialNumber, signature, issuer, validity, subject
        repeat(4) {
            field = tlv(der, p)
            p = field.end
        }
        val subject = tlv(der, p)
        return der.copyOfRange(subject.start, subject.end)
    }
}
