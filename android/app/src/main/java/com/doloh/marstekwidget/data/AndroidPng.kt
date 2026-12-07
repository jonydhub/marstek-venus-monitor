package com.doloh.marstekwidget.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.doloh.marstekwidget.outage.OutageSourceException
import com.doloh.marstekwidget.outage.PixelImage
import com.doloh.marstekwidget.outage.PngDecoder

/**
 * Schedule PNGs → ARGB pixels with the platform decoder. The size was already checked from the PNG header
 * ([com.doloh.marstekwidget.outage.ZakarpattiaParser.checkHeader]); the table parsing itself is pure Kotlin.
 */
object AndroidPngDecoder : PngDecoder {
    override fun decode(png: ByteArray): PixelImage {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
            inPremultiplied = false
        }
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size, options)
            ?: throw OutageSourceException("not a readable PNG")
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return PixelImage(bitmap.width, bitmap.height, pixels)
        } finally {
            bitmap.recycle()
        }
    }
}
