package cc.lab217.labmaster

import cc.iwakura.total3.posil.ParcelOut
import cc.iwakura.total3.posil.Posil
import org.json.JSONObject

/**
 * PED (secure processor) operations that need the ids posrelay refuses.
 *
 * posrelay denies the PED/key/PIN ranges (63, 86, 128-157, 241, 65528-65535) with
 * REQUEST_NOT_SUPPORTED for every app, so the agent's POSIL client cannot reach them. The
 * same POSIL frames sent straight to `/dev/socket/posild` do work; only root can open that
 * socket, so this object asks `labrootd` (`posil <hexframe> <timeout_ms>`) to relay one frame.
 *
 * Wire shapes are those of `com.pos.service.posil.POSIL.Ped*` (the daemon builds the SP
 * request itself from raw parcel fields): most PED requests write each argument with
 * `Parcel.writeInt`/`writeByteArray`/`writeString` and NO leading count, while the "ints"
 * commands (SYS_SELF_CHECK 17, PED_GET_DUKPT_KSN 142, PED_GET_RANDOM 144) do carry a count.
 *
 * Keys are never read out: the SP only answers with KCV, KSN, cryptograms and the results of
 * operations it performs internally with the loaded keys.
 */
object PedOps {
    // PED request ids (POSILConstants)
    const val PED_CALC_DES = 128
    const val PED_CALC_DES_EX = 63
    const val PED_WRITE_KEY = 129
    const val PED_WRITE_TIK = 130
    const val PED_WRITE_TIK_AES = 65535
    const val PED_GET_PIN_BLOCK = 131
    const val PED_GET_MAC = 132
    const val PED_GET_MAC_DUKPT = 133
    const val PED_GET_MAC_DUKPT_AES = 65533
    const val PED_VERIFY_PLAIN_PIN = 134
    const val PED_VERIFY_CIPHER_PIN = 135
    const val PED_GET_KCV = 136
    const val PED_ERASE = 138
    const val PED_WRITE_RSA_KEY = 139
    const val PED_RSA_RECOVER = 140
    const val PED_DUKPT_DES = 141
    const val PED_GET_DUKPT_KSN = 142
    const val PED_DUKPT_INCREASE_KSN = 143
    const val PED_GET_RANDOM = 144
    const val PED_READ_ENCRYPT_MAG = 145
    const val PED_KEY_MANAGE = 147
    const val PED_GET_RSA_KEY = 151
    const val PED_READ_RSA_KEY = 152
    const val PED_CALC_SM4 = 155
    const val PED_GET_SM2 = 156
    const val PED_ERASE_WITH_TYPE = 157
    const val PED_ERASE_DUKPT_KEY = 241
    const val PED_WRITE_TR31 = 65531
    const val PED_DUKPT_AES = 65534

    const val SYS_GET_VERSION = 16
    const val SYS_SELF_CHECK = 17
    const val SYS_GET_SYSTEM_INFO = 26

    /** Key types as POIHsmManage numbers them (com.pos.sdk.security.POIHsmManage.PED_*). */
    val KEY_TYPES: Map<Int, String> = linkedMapOf(
        1 to "TLK", 2 to "TMK", 3 to "TPK", 4 to "TAK", 5 to "TDK",
        6 to "TEK", 7 to "TIK", 9 to "TTK", 17 to "TRK",
    )

    /** PED state as the SP prints it in SYS_GET_VERSION (`PEDSTA=n`). */
    val PED_STATES: Map<Int, String> = linkedMapOf(
        0 to "PED_BLANK", 1 to "PED_TBLANK", 2 to "PED_NORMAL", 3 to "PED_TAMPERED",
    )

    /** DUKPT operation kinds (POIHsmManage.PED_DUKPT_TYPE_*). */
    val DUKPT_TYPES: Map<Int, String> = linkedMapOf(
        0 to "MAC", 1 to "DATA_REQUEST", 2 to "DATA_RESPONSE", 3 to "PIN",
    )

    data class Reply(val error: Int, val spCode: Int, val data: ByteArray?, val raw: ByteArray)

    class RootdDown(message: String) : Exception(message)

    /** Thrown when the terminal does not answer at all (no frame before the deadline). */
    class NoReply(message: String) : Exception(message)

    fun hex(b: ByteArray?): String = b?.joinToString("") { "%02X".format(it) } ?: ""

    fun unhex(s: String): ByteArray {
        val t = s.trim().replace(" ", "").replace(":", "")
        require(t.length % 2 == 0) { "hex impar" }
        return ByteArray(t.length / 2) { i -> t.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /** One request/response exchange with `/dev/socket/posild`, relayed by labrootd. */
    fun exchange(cmd: Int, args: ByteArray, timeoutMs: Int): Reply {
        val frame = Posil.frame(cmd, 1, args)
        val line = Lab.rootd("posil ${hex(frame)} $timeoutMs", timeoutMs + 2_500).trim()
        if (!line.startsWith("ok ")) {
            throw RootdDown(line.ifEmpty { "labrootd no responde en :9092 (lab.sh rootd)" })
        }
        val bytes = unhex(line.substring(3))
        var pos = 0
        while (pos + 4 <= bytes.size) {
            val n = ((bytes[pos].toInt() and 0xff) shl 24) or ((bytes[pos + 1].toInt() and 0xff) shl 16) or
                ((bytes[pos + 2].toInt() and 0xff) shl 8) or (bytes[pos + 3].toInt() and 0xff)
            if (n <= 0 || pos + 4 + n > bytes.size) break
            val p = ParcelIn(bytes, pos + 4, pos + 4 + n)
            val type = p.intOr(-1)
            if (type == 0) {
                val serial = p.intOr(-1)
                val error = p.intOr(-1)
                if (error != 0) return Reply(error, -1, null, bytes)
                // GeneralRsp: startTag, packLen, packNo, spCmd, code, data
                if (p.left() >= 24) {
                    p.intOr(0); p.intOr(0); p.intOr(0)
                    val spCmd = p.intOr(-1)
                    val code = p.intOr(-1)
                    val len = p.intOr(-1)
                    val data = if (len in 0..p.left()) p.bytesOf(len) else null
                    if (cmd == 1) return Reply(error, code, data, bytes)   // GET_SP_STATUS is not a general
                    if (spCmd == cmd || serial == 1) return Reply(error, code, data, bytes)
                }
                return Reply(error, -1, null, bytes)
            }
            pos += 4 + n
        }
        throw NoReply("sin respuesta del procesador seguro en $timeoutMs ms")
    }

    /** Reads n little-endian bytes as a Parcel slice. */
    private class ParcelIn(private val b: ByteArray, private var i: Int, private val end: Int) {
        fun left() = end - i
        fun intOr(default: Int): Int {
            if (end - i < 4) return default
            val v = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8) or
                ((b[i + 2].toInt() and 0xff) shl 16) or ((b[i + 3].toInt() and 0xff) shl 24)
            i += 4
            return v
        }
        fun bytesOf(n: Int): ByteArray = b.copyOfRange(i, i + n).also { i += n }
    }

    // ---------------------------------------------------------------------------------- queries

    /** `SYS_GET_VERSION` (void): ASCII "SP_Vx.y.z ... PEDSTA=n". */
    fun version(): JSONObject {
        val r = exchange(SYS_GET_VERSION, ByteArray(0), 3_000)
        val ascii = r.data?.toString(Charsets.ISO_8859_1) ?: ""
        val state = Regex("PEDSTA=(\\d+)").find(ascii)?.groupValues?.get(1)?.toIntOrNull()
        return JSONObject().put("ok", r.error == 0).put("error", r.error)
            .put("version", hex(r.data)).put("ascii", ascii.trim())
            .put("pedState", state ?: -1)
            .put("pedStateName", PED_STATES[state] ?: "?")
    }

    /** `SYS_SELF_CHECK` ints [mask]. */
    fun selfCheck(mask: Int = 16): JSONObject {
        val r = exchange(SYS_SELF_CHECK, ParcelOut().ints(mask).toByteArray(), 20_000)
        return JSONObject().put("ok", r.error == 0 && r.spCode == 0)
            .put("error", r.error).put("code", r.spCode)
    }

    fun random(length: Int = 8): JSONObject {
        val r = exchange(PED_GET_RANDOM, ParcelOut().ints(length).toByteArray(), 4_000)
        return JSONObject().put("ok", r.error == 0 && r.spCode == 0)
            .put("error", r.error).put("code", r.spCode).put("data", hex(r.data))
    }

    /** `PED_GET_KCV`: keyType, keyIdx, checkMode, checkBuf (raw parcel, no count). */
    fun kcv(keyType: Int, index: Int, mode: Int = 0, checkBuf: ByteArray = ByteArray(0)): JSONObject {
        val args = ParcelOut().int(keyType).int(index).int(mode).bytes(checkBuf).toByteArray()
        val r = exchange(PED_GET_KCV, args, 3_000)
        // success data: [len][len bytes]
        val kcv = r.data?.let { d -> if (d.isNotEmpty() && d.size >= 1 + d[0].toInt()) d.copyOfRange(1, 1 + d[0].toInt()) else d }
        return JSONObject().put("ok", r.error == 0 && r.spCode == 0)
            .put("error", r.error).put("code", r.spCode).put("kcv", hex(kcv))
    }

    fun ksn(group: Int): JSONObject {
        val r = exchange(PED_GET_DUKPT_KSN, ParcelOut().ints(group).toByteArray(), 3_000)
        return JSONObject().put("ok", r.error == 0 && r.spCode == 0)
            .put("error", r.error).put("code", r.spCode).put("ksn", hex(r.data))
    }

    /**
     * Walks the key types the SDK knows and the DUKPT groups. A slot is "loaded" when the SP
     * returns code 0 with a non-zero KCV. Indices above the first empty one usually answer
     * 0xFED3 (index out of range) and are skipped early.
     */
    fun inventory(maxIndex: Int = 8, maxGroup: Int = 16): JSONObject {
        val slots = org.json.JSONArray()
        for ((type, _) in KEY_TYPES) {
            for (index in 0 until maxIndex) {
                val k = kcv(type, index)
                if (k.optBoolean("ok") && k.optString("kcv").isNotEmpty() && k.optString("kcv") != "0000000000000000") {
                    slots.put(JSONObject().put("type", type).put("index", index).put("kcv", k.getString("kcv")))
                } else if (k.optInt("code") == 65235 || k.optInt("code") == 65226) {
                    break   // index out of range / type unsupported: no point walking up
                }
                if (!k.optBoolean("ok") && k.optInt("error") != 0) break
            }
        }
        val groups = org.json.JSONArray()
        for (g in 0 until maxGroup) {
            val k = ksn(g)
            if (k.optBoolean("ok") && k.getString("ksn").isNotEmpty()) {
                groups.put(JSONObject().put("group", g).put("ksn", k.getString("ksn")))
            }
        }
        return JSONObject().put("ok", true).put("slots", slots).put("groups", groups)
    }

    // ------------------------------------------------------------------------------- operations

    /** `PED_GET_MAC_DUKPT` (raw parcel int,int,bytes): MAC under a DUKPT group. */
    fun macDukpt(group: Int, mode: Int, data: ByteArray): JSONObject {
        val args = ParcelOut().int(group).int(mode).bytes(data).toByteArray()
        val r = exchange(PED_GET_MAC_DUKPT, args, 5_000)
        return JSONObject().put("ok", r.error == 0 && r.spCode == 0)
            .put("error", r.error).put("code", r.spCode).put("data", hex(r.data))
    }

    /** `PED_DUKPT_DES` (raw parcel int,int,bytes,int,bytes): DUKPT operation. */
    fun dukptDes(group: Int, type: Int, iv: ByteArray, mode: Int, data: ByteArray): JSONObject {
        val args = ParcelOut().int(group).int(type).bytes(iv).int(mode).bytes(data).toByteArray()
        val r = exchange(PED_DUKPT_DES, args, 5_000)
        return JSONObject().put("ok", r.error == 0 && r.spCode == 0)
            .put("error", r.error).put("code", r.spCode).put("data", hex(r.data))
    }

    /** `PED_CALC_DES` (raw parcel int keyType, int keyIdx, bytes data, int mode). */
    fun calcDes(keyType: Int, keyIdx: Int, mode: Int, data: ByteArray): JSONObject {
        val args = ParcelOut().int(keyType).int(keyIdx).bytes(data).int(mode).toByteArray()
        val r = exchange(PED_CALC_DES, args, 5_000)
        return JSONObject().put("ok", r.error == 0 && r.spCode == 0)
            .put("error", r.error).put("code", r.spCode).put("data", hex(r.data))
    }

    /** `PED_GET_PIN_BLOCK` (raw parcel 4 ints, bytes, string, int rotation, int 0). */
    fun pinBlock(
        fetchMode: Int, idxOrGroup: Int, fmt: Int, timeoutMs: Int,
        prompt: ByteArray, expectedLengths: String, rotation: Int = 0,
    ): JSONObject {
        val args = ParcelOut().int(fetchMode).int(idxOrGroup).int(fmt).int(timeoutMs)
            .bytes(prompt).str(expectedLengths).int(rotation).int(0).toByteArray()
        val r = exchange(PED_GET_PIN_BLOCK, args, timeoutMs + 2_000)
        return JSONObject().put("ok", r.error == 0 && r.spCode == 0)
            .put("error", r.error).put("code", r.spCode).put("data", hex(r.data))
    }

    /** `PED_VERIFY_PLAIN_PIN` (raw parcel 3 ints, string, int rotation, int 0). */
    fun verifyPlainPin(slot: Int, mode: Int, timeoutMs: Int, expectedLengths: String, rotation: Int = 0): JSONObject {
        val args = ParcelOut().int(slot).int(mode).int(timeoutMs)
            .str(expectedLengths).int(rotation).int(0).toByteArray()
        val r = exchange(PED_VERIFY_PLAIN_PIN, args, timeoutMs + 2_000)
        return JSONObject().put("ok", r.error == 0 && r.spCode == 0)
            .put("error", r.error).put("code", r.spCode).put("data", hex(r.data))
    }

    /** Raw PED/POSIL command by id: research escape hatch (id + args hex). */
    fun raw(cmd: Int, args: ByteArray, timeoutMs: Int): JSONObject {
        val r = exchange(cmd, args, timeoutMs)
        return JSONObject().put("ok", r.error == 0).put("error", r.error)
            .put("spcmd", cmd).put("code", r.spCode).put("data", hex(r.data))
    }
}
