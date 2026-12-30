package com.meteorcam.session.stack

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Writes an uncompressed 16-bit Bayer DNG from a master plane.
 * Used for a finished dark, which is no longer a camera Image.
 */
fun writeBayerDng(
    output: OutputStream,
    samples: FloatArray,
    width: Int,
    height: Int,
    cfa: String?,
    blackLevel: Float,
    whiteLevel: Int,
    cameraModel: String,
    description: String,
    orientation: Int = 1,
    colorMatrix: List<Int> = emptyList(),
    calibrationIlluminant: Int = 21,
) {
    require(width > 0 && height > 0 && samples.size >= width * height)
    val white = whiteLevel.coerceIn(1, 65535)
    val pixelBytes = width * height * 2
    val pattern = cfaBytes(cfa)
    val model = cameraModel.ifBlank { "MeteorCam" }.take(63)
    val note = description.take(120)
    val tags = ArrayList<TiffTag>()
    tags += TiffTag.long(254, 0)
    tags += TiffTag.long(256, width)
    tags += TiffTag.long(257, height)
    tags += TiffTag.short(258, 16)
    tags += TiffTag.short(259, 1)
    tags += TiffTag.short(262, 32803)
    tags += TiffTag.ascii(271, "MeteorCam")
    tags += TiffTag.ascii(272, model)
    tags += TiffTag.long(273, 0) // StripOffsets, filled after the directory size is known
    tags += TiffTag.short(274, orientation.coerceIn(1, 8))
    tags += TiffTag.short(277, 1)
    tags += TiffTag.long(278, height)
    tags += TiffTag.long(279, pixelBytes)
    tags += TiffTag.rational(282, 72, 1)
    tags += TiffTag.rational(283, 72, 1)
    tags += TiffTag.short(284, 1)
    tags += TiffTag.short(296, 2)
    tags += TiffTag.ascii(305, "MeteorCam")
    tags += TiffTag.ascii(270, note)
    tags += TiffTag.shorts(33421, shortArrayOf(2, 2))
    tags += TiffTag.bytes(33422, pattern)
    tags += TiffTag.bytes(50706, byteArrayOf(1, 4, 0, 0))
    tags += TiffTag.bytes(50707, byteArrayOf(1, 1, 0, 0))
    tags += TiffTag.ascii(50708, model)
    tags += TiffTag.bytes(50710, byteArrayOf(0, 1, 2))
    tags += TiffTag.short(50714, blackLevel.roundToInt().coerceIn(0, 65535))
    tags += TiffTag.long(50717, white)
    tags += TiffTag.srationalMatrix(50721, colorMatrix)
    tags += TiffTag.rationals(50728, intArrayOf(1, 1, 1, 1, 1, 1))
    tags += TiffTag.short(50778, calibrationIlluminant.coerceIn(1, 255))
    tags.sortBy { it.id }

    val ifdOffset = 8
    val ifdBytes = 2 + tags.size * 12 + 4
    var extra = ifdOffset + ifdBytes
    for (tag in tags) {
        if (tag.payload.size > 4) {
            tag.extraOffset = extra
            extra += tag.payload.size
            if (extra and 1 == 1) extra += 1
        }
    }
    val stripOffset = extra
    tags.first { it.id == 273 }.setLong(stripOffset)

    val header = ByteBuffer.allocate(stripOffset).order(ByteOrder.LITTLE_ENDIAN)
    header.put('I'.code.toByte())
    header.put('I'.code.toByte())
    header.putShort(42)
    header.putInt(ifdOffset)
    header.putShort(tags.size.toShort())
    for (tag in tags) tag.writeEntry(header)
    header.putInt(0)
    for (tag in tags) {
        if (tag.payload.size > 4) {
            header.position(tag.extraOffset)
            header.put(tag.payload)
        }
    }
    output.write(header.array())
    val chunk = ByteArray(16 * 1024)
    val chunkBuf = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
    var index = 0
    val total = width * height
    while (index < total) {
        chunkBuf.clear()
        val count = minOf(chunk.size / 2, total - index)
        for (n in 0 until count) {
            val value = samples[index + n]
            val raw = if (value.isFinite()) value.roundToInt().coerceIn(0, white) else 0
            chunkBuf.putShort(raw.toShort())
        }
        output.write(chunk, 0, count * 2)
        index += count
    }
}

private fun cfaBytes(cfa: String?): ByteArray = when (cfa) {
    "GRBG" -> byteArrayOf(1, 0, 2, 1)
    "GBRG" -> byteArrayOf(1, 2, 0, 1)
    "BGGR" -> byteArrayOf(2, 1, 1, 0)
    else -> byteArrayOf(0, 1, 1, 2)
}

private class TiffTag(
    val id: Int,
    val type: Int,
    val count: Int,
    val payload: ByteArray,
) {
    var extraOffset = 0

    fun setLong(value: Int) {
        ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
    }

    fun writeEntry(out: ByteBuffer) {
        out.putShort(id.toShort())
        out.putShort(type.toShort())
        out.putInt(count)
        if (payload.size <= 4) {
            out.put(payload)
            repeat(4 - payload.size) { out.put(0) }
        } else {
            out.putInt(extraOffset)
        }
    }

    companion object {
        fun short(id: Int, value: Int) = TiffTag(id, 3, 1, leShort(value))
        fun shorts(id: Int, values: ShortArray): TiffTag {
            val bytes = ByteArray(values.size * 2)
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            for (value in values) buf.putShort(value)
            return TiffTag(id, 3, values.size, bytes)
        }
        fun long(id: Int, value: Int) = TiffTag(id, 4, 1, leInt(value))
        fun rational(id: Int, num: Int, den: Int): TiffTag {
            val bytes = ByteArray(8)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(num).putInt(den)
            return TiffTag(id, 5, 1, bytes)
        }
        fun rationals(id: Int, numDen: IntArray): TiffTag {
            val bytes = ByteArray(numDen.size * 4)
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            for (value in numDen) buf.putInt(value)
            return TiffTag(id, 5, numDen.size / 2, bytes)
        }
        fun ascii(id: Int, text: String): TiffTag {
            val bytes = (text + "\u0000").toByteArray(Charsets.US_ASCII)
            return TiffTag(id, 2, bytes.size, bytes)
        }
        fun bytes(id: Int, values: ByteArray) = TiffTag(id, 1, values.size, values)
        fun srationalMatrix(id: Int, matrix: List<Int> = emptyList()): TiffTag {
            val bytes = ByteArray(9 * 8)
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val usable = matrix.size >= 18 && (0 until 9).all { matrix[it * 2 + 1] != 0 }
            for (i in 0 until 9) {
                if (usable) {
                    buf.putInt(matrix[i * 2])
                    buf.putInt(matrix[i * 2 + 1])
                } else {
                    buf.putInt(if (i % 4 == 0) 1 else 0)
                    buf.putInt(1)
                }
            }
            return TiffTag(id, 10, 9, bytes)
        }
        private fun leShort(value: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort()).array()
        private fun leInt(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
    }
}
