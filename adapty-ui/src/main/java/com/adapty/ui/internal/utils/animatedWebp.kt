package com.adapty.ui.internal.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.adapty.ui.AdaptyUI.FlowConfiguration.Asset.Image.Dimension
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream

internal class AnimatedWebpFrame(
    val canvasWidth: Int,
    val canvasHeight: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val webp: ByteArray,
) {
    val coversCanvas get() = width == canvasWidth && height == canvasHeight
}

internal fun decodeAnimatedWebpFirstFrame(input: InputStream, reqDim: Int, dim: Dimension): Bitmap? {
    val frame = readAnimatedWebpFirstFrame(input) ?: return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(frame.webp, 0, frame.webp.size, bounds)
    if (bounds.outWidth != frame.width || bounds.outHeight != frame.height) return null

    val sampleSize = if (reqDim <= 0) 1 else calculateInSampleSize(
        when (dim) {
            Dimension.WIDTH -> frame.canvasWidth
            Dimension.HEIGHT -> frame.canvasHeight
        },
        reqDim,
    )
    val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    val bitmap = BitmapFactory.decodeByteArray(frame.webp, 0, frame.webp.size, options) ?: return null
    if (frame.coversCanvas) return bitmap

    val canvasBitmap = Bitmap.createBitmap(
        (frame.canvasWidth / sampleSize).coerceAtLeast(1),
        (frame.canvasHeight / sampleSize).coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    val scaleX = canvasBitmap.width.toFloat() / frame.canvasWidth
    val scaleY = canvasBitmap.height.toFloat() / frame.canvasHeight
    val frameRect = RectF(
        frame.x * scaleX,
        frame.y * scaleY,
        (frame.x + frame.width) * scaleX,
        (frame.y + frame.height) * scaleY,
    )
    Canvas(canvasBitmap).drawBitmap(bitmap, null, frameRect, Paint(Paint.FILTER_BITMAP_FLAG))
    bitmap.recycle()
    return canvasBitmap
}

internal fun readAnimatedWebpFirstFrame(input: InputStream): AnimatedWebpFrame? =
    try {
        input.buffered().readFirstFrame()
    } catch (e: EOFException) {
        null
    }

private fun InputStream.readFirstFrame(): AnimatedWebpFrame? {
    if (readTag() != "RIFF") return null
    readUInt32()
    if (readTag() != "WEBP" || readTag() != "VP8X") return null
    val header = readChunk(readUInt32())
    if (header.size < VP8X_SIZE || header[0].toInt() and ANIMATION_FLAG == 0) return null
    val canvasWidth = header.uint24(4) + 1
    val canvasHeight = header.uint24(7) + 1

    while (true) {
        val tag = readTag()
        val data = readChunk(readUInt32())
        if (tag != "ANMF") continue

        if (data.size < ANMF_HEADER_SIZE) return null
        val x = data.uint24(0) * 2
        val y = data.uint24(3) * 2
        val width = data.uint24(6) + 1
        val height = data.uint24(9) + 1
        if (x + width > canvasWidth || y + height > canvasHeight) return null
        val webp = data.inputStream(ANMF_HEADER_SIZE, data.size - ANMF_HEADER_SIZE).readStillWebp(width, height)
            ?: return null
        return AnimatedWebpFrame(canvasWidth, canvasHeight, x, y, width, height, webp)
    }
}

private fun InputStream.readStillWebp(width: Int, height: Int): ByteArray? {
    var alpha: ByteArray? = null
    while (true) {
        val tag = readTag()
        val data = readChunk(readUInt32())
        when (tag) {
            "ALPH" -> alpha = data
            "VP8 ", "VP8L" -> {
                val chunks = ByteArrayOutputStream()
                if (alpha != null) {
                    val header = ByteArray(VP8X_SIZE)
                    header[0] = ALPHA_FLAG.toByte()
                    header.putUInt24(4, width - 1)
                    header.putUInt24(7, height - 1)
                    chunks.writeChunk("VP8X", header)
                    chunks.writeChunk("ALPH", alpha)
                }
                chunks.writeChunk(tag, data)
                return ByteArrayOutputStream().apply {
                    writeChunk("RIFF", "WEBP".toByteArray(Charsets.US_ASCII) + chunks.toByteArray())
                }.toByteArray()
            }
        }
    }
}

private const val VP8X_SIZE = 10
private const val ANMF_HEADER_SIZE = 16
private const val ANIMATION_FLAG = 0x02
private const val ALPHA_FLAG = 0x10

private fun InputStream.readTag(): String = String(readExactly(4), Charsets.US_ASCII)

private fun InputStream.readUInt32(): Long {
    val bytes = readExactly(4)
    return bytes.uint24(0).toLong() or ((bytes[3].toLong() and 0xFF) shl 24)
}

private fun InputStream.readChunk(size: Long): ByteArray =
    readExactly(size).also { if (size % 2 == 1L) read() }

private fun InputStream.readExactly(size: Long): ByteArray {
    val out = ByteArrayOutputStream(size.coerceAtMost(DEFAULT_BUFFER_SIZE.toLong()).toInt())
    val buffer = ByteArray(size.coerceAtMost(DEFAULT_BUFFER_SIZE.toLong()).toInt())
    var left = size
    while (left > 0) {
        val count = read(buffer, 0, left.coerceAtMost(buffer.size.toLong()).toInt())
        if (count < 0) throw EOFException()
        out.write(buffer, 0, count)
        left -= count
    }
    return out.toByteArray()
}

private fun InputStream.readExactly(size: Int): ByteArray = readExactly(size.toLong())

private fun ByteArray.uint24(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or
        ((this[offset + 1].toInt() and 0xFF) shl 8) or
        ((this[offset + 2].toInt() and 0xFF) shl 16)

private fun ByteArray.putUInt24(offset: Int, value: Int) {
    for (i in 0..2) this[offset + i] = (value shr (8 * i)).toByte()
}

private fun ByteArrayOutputStream.writeChunk(tag: String, data: ByteArray) {
    write(tag.toByteArray(Charsets.US_ASCII))
    for (i in 0..3) write(data.size shr (8 * i))
    write(data)
    if (data.size % 2 == 1) write(0)
}
