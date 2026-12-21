package cc.iwakura.total3.posil

/**
 * The small customer-facing display. It is not an Android display and not behind POSIL: a raw
 * SPI panel at [NODE] that takes one whole frame per `write()`. From the developer guide's
 * FRONT_DISPLAY.md.
 *
 * The buffer is portrait, 172 × 378; the panel is mounted landscape, so draw in a 378 × 172
 * space rotated by -90° (translate(0, 378), rotate(-90)) into the portrait bitmap.
 */
object FrontPanel {
    const val NODE = "/dev/xcspilcm"
    const val WIDTH = 172
    const val HEIGHT = 378
    const val FRAME_BYTES = WIDTH * HEIGHT * 2

    /** ARGB pixels of the portrait buffer to RGB565, high byte first. Reuses [frame] when given. */
    fun pack(pixels: IntArray, frame: ByteArray = ByteArray(FRAME_BYTES)): ByteArray {
        require(pixels.size == WIDTH * HEIGHT && frame.size == FRAME_BYTES) { "the panel is $WIDTH x $HEIGHT" }
        for (i in pixels.indices) {
            val p = pixels[i]
            val v = ((p shr 8) and 0xF800) or ((p shr 5) and 0x07E0) or ((p shr 3) and 0x001F)
            frame[2 * i] = (v shr 8).toByte()
            frame[2 * i + 1] = v.toByte()
        }
        return frame
    }
}
