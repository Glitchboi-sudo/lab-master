package cc.iwakura.total3.posil

/**
 * Read-only inspection of the PED, for EMVy's lab work.
 *
 * The shared [Posil] allow-list exists because an app that can reach the card readers can also
 * reach the PIN pad and the keys, and most of that surface has no business being in an app we
 * write. This module keeps that rule and widens it by the smallest amount that answers one
 * question: **what is loaded in this terminal's PED, and is the PED healthy?**
 *
 * What it may send (all of it is query-only and returns no key material):
 *
 *   16  SYS_GET_VERSION        firmware version of the secure processor
 *   26  SYS_GET_SYSTEM_INFO    TLV system info
 *   17  SYS_SELF_CHECK         hardware self-test, including the key store
 *   136 PED_GET_KCV            key check value of a slot: 3 bytes derived from the key,
 *                              published on purpose so two parties can confirm they loaded
 *                              the same key. It is not the key and does not reveal it.
 *   142 PED_GET_DUKPT_KSN      the KSN of a DUKPT group: a counter plus a device id that
 *                              travels in the clear inside every transaction anyway.
 *   144 PED_GET_RANDOM         the PED's RNG, useful to prove the PED answers at all.
 *
 * What it will never send, and why — this list is the point of the file, do not grow it:
 *
 *   129/130/139/65535/65531  PED_WRITE_*    loading keys needs the admin credentials and
 *                                           overwrites the acquirer's injected material
 *   138/157/241              PED_ERASE_*    irreversible: wipes the merchant's keys, the
 *                                           terminal then needs re-injection to work
 *   131/146/65529            PED_GET_PIN_BLOCK*, PSAM   captures a cardholder PIN
 *   134/135/65528            PED_VERIFY_*_PIN           captures a cardholder PIN
 *   132/133/65533            PED_GET_MAC*   produces message authentication codes with the
 *                                           acquirer's TAK: cryptograms their switch accepts
 *   128/63/141/65534/155     PED_CALC_*, PED_DUKPT_*    same, for data and PIN keys
 *   147                      PED_KEY_MANAGE admin A/B credentials and terminal unlock
 *   20/148/149               SYS_UNLOCK, remote unlock  tamper state
 *   145                      PED_READ_ENCRYPT_MAG_DATA  cardholder data, and it returns the
 *                                           track encrypted anyway: no use for reading
 *
 * Inventory, not extraction: a KCV proves a slot is loaded and lets you tell two keys apart.
 * If you need to show that a key is reachable, the KCV and the KSN are the evidence; the key
 * itself is never the evidence.
 */
object PedInspect {

    const val SYS_GET_VERSION = 16
    const val SYS_SELF_CHECK = 17
    const val SYS_GET_SYSTEM_INFO = 26
    const val PED_GET_KCV = 136
    const val PED_GET_DUKPT_KSN = 142
    const val PED_GET_RANDOM = 144

    /** Add this to [Posil.ALLOWED] only through [Posil.allowInspection]; see the patch note. */
    val ALLOWED_INSPECT = setOf(
        SYS_GET_VERSION, SYS_SELF_CHECK, SYS_GET_SYSTEM_INFO,
        PED_GET_KCV, PED_GET_DUKPT_KSN, PED_GET_RANDOM,
    )

    /** `SysHwSelfCheck` masks, from the stock SDK's POIHsmManage. */
    object SelfCheck {
        const val MAG = 1
        const val ICC = 2
        const val PICC = 4
        const val FLASH = 8
        const val KEY = 16
        const val ALL = 255
    }

    /** Key types as the stock SDK numbers them. Slot meaning is acquirer-specific. */
    object KeyType {
        const val TLK = 0
        const val TMK = 1
        const val TPK = 2
        const val TAK = 3
        const val TDK = 4
        const val DUKPT = 5
    }

    data class SlotProbe(val keyType: Int, val index: Int, val error: Int, val kcv: ByteArray?) {
        val loaded get() = error == 0 && kcv != null && kcv.any { it.toInt() != 0 }
        override fun equals(other: Any?) = other is SlotProbe && keyType == other.keyType && index == other.index
        override fun hashCode() = keyType * 1000 + index
    }

    data class DukptProbe(val group: Int, val error: Int, val ksn: ByteArray?) {
        val loaded get() = error == 0 && ksn != null && ksn.any { it.toInt() != 0 }
    }

    /** Secure processor firmware version. */
    fun version(client: PosilClient): ByteArray? =
        client.request(SYS_GET_VERSION).takeIf { it.ok }?.body?.data

    /**
     * Hardware self-test. [mask] is a bitwise OR of [SelfCheck]. Non-destructive, but it does
     * exercise the readers: do not run it while a card session is open.
     */
    fun selfCheck(client: PosilClient, mask: Int = SelfCheck.KEY): PosilClient.Reply =
        client.request(SYS_SELF_CHECK, ParcelOut().ints(mask).toByteArray(), timeoutMs = 15_000)

    /**
     * Key check value of one slot. [checkMode] and [checkBuf] follow the stock SDK's
     * `PedKcvInfo`; mode 0 with an empty buffer is the plain "encrypt zeros" KCV.
     *
     * Note the argument shape: unlike most POSIL requests this one has no leading count, which
     * is how the stock service encodes it (`POSIL.PedGetKcv`).
     */
    fun kcv(
        client: PosilClient,
        keyType: Int,
        index: Int,
        checkMode: Int = 0,
        checkBuf: ByteArray = ByteArray(0),
    ): SlotProbe {
        val args = ParcelOut().int(keyType).int(index).int(checkMode).bytes(checkBuf).toByteArray()
        val reply = client.request(PED_GET_KCV, args)
        return SlotProbe(keyType, index, if (reply.ok) 0 else reply.body.code, reply.body.data)
    }

    /** KSN of a DUKPT group. */
    fun dukptKsn(client: PosilClient, group: Int): DukptProbe {
        val reply = client.request(PED_GET_DUKPT_KSN, ParcelOut().ints(group).toByteArray())
        return DukptProbe(group, if (reply.ok) 0 else reply.body.code, reply.body.data)
    }

    fun random(client: PosilClient, length: Int = 8): ByteArray? =
        client.request(PED_GET_RANDOM, ParcelOut().ints(length).toByteArray()).takeIf { it.ok }?.body?.data

    /**
     * Walks the slot space and reports which slots answer. This is the inventory: it says
     * "TPK index 3 is loaded, KCV A1B2C3" and never more than that.
     *
     * Keep [indices] small on a first run. Each probe is a round trip to the secure processor
     * and a wrong key type can return a slow error.
     */
    fun inventory(
        client: PosilClient,
        keyTypes: List<Int> = listOf(KeyType.TLK, KeyType.TMK, KeyType.TPK, KeyType.TAK, KeyType.TDK),
        indices: IntRange = 0..15,
        dukptGroups: IntRange = 0..9,
    ): Pair<List<SlotProbe>, List<DukptProbe>> {
        val slots = mutableListOf<SlotProbe>()
        for (type in keyTypes) for (i in indices) {
            slots += runCatching { kcv(client, type, i) }
                .getOrElse { SlotProbe(type, i, -1, null) }
        }
        val groups = dukptGroups.map { g ->
            runCatching { dukptKsn(client, g) }.getOrElse { DukptProbe(g, -1, null) }
        }
        return slots.filter { it.loaded } to groups.filter { it.loaded }
    }

    fun report(slots: List<SlotProbe>, groups: List<DukptProbe>): String = buildString {
        appendLine("PED inventory")
        if (slots.isEmpty() && groups.isEmpty()) appendLine("  no slot answered")
        slots.forEach {
            appendLine("  type=%d index=%-3d KCV=%s".format(it.keyType, it.index, it.kcv!!.hex()))
        }
        groups.forEach {
            appendLine("  DUKPT group=%-3d KSN=%s".format(it.group, it.ksn!!.hex()))
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02X".format(it) }
}
