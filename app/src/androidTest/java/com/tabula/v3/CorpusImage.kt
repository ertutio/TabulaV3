package com.tabula.v3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/** The same index has the same image and album at all three scales. */
internal class CorpusImage(val index: Int) {
    private val slot = index % 100
    private val screenshot = slot == 1 || slot == 3
    private val dimensions = when (slot) {
        0 -> 4096 to 3072
        1 -> 640 to 8192
        2 -> 3840 to 1080
        3 -> 1080 to 2400
        in 4..7 -> 1920 to 1080
        else -> when (index % 6) {
            0 -> 720 to 960
            1 -> 854 to 480
            2 -> 640 to 640
            3 -> 1280 to 720
            4 -> 405 to 720
            else -> 600 to 800
        }
    }
    val width = dimensions.first
    val height = dimensions.second
    val extension = when {
        screenshot || slot in 8..10 -> "png"
        slot >= 11 && index % 9 == 0 -> "webp"
        else -> "jpg"
    }
    val mime = if (extension == "jpg") "image/jpeg" else "image/$extension"
    val album: String
        get() {
            if (screenshot) return "Screenshots"
            // Count non-screenshots only so all 127 other buckets exist even at 180.
            val ordinal = index - index / 100 * 2 - (if (slot >= 2) 1 else 0) - (if (slot >= 4) 1 else 0)
            return "Scene-" + (ordinal % 127).toString().padStart(3, '0')
        }

    fun encode(): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val random = Random(index + 123456)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val w = width.toFloat()
            val h = height.toFloat()
            if (screenshot) {
                val dark = index / 100 % 2 == 1
                canvas.drawColor(if (dark) Color.DKGRAY else Color.WHITE)
                paint.textSize = w / 22
                for (row in 0..(height * 5 / width)) {
                    val y = row * w / 5f
                    paint.color = Color.rgb(30, random.nextInt(90, 195), 210)
                    canvas.drawCircle(w * .1f, y + w * .1f, w * .057f, paint)
                    paint.color = if (dark) Color.WHITE else Color.BLACK
                    canvas.drawText("Tabula   $index  /  $row", w * .2f, y + w * .09f, paint)
                    paint.color = Color.GRAY
                    canvas.drawRect(w * .2f, y + w * .13f, w * (.5f + random.nextFloat() * .45f), y + w * .15f, paint)
                }
            } else {
                val hue = random.nextFloat() * 360
                fun tint(offset: Float, light: Float) =
                    Color.HSVToColor(floatArrayOf((hue + offset) % 360, .62f, light))
                paint.shader = LinearGradient(
                    0f, 0f, w * random.nextFloat(), h, tint(0f, .56f), tint(65f, .99f), Shader.TileMode.CLAMP
                )
                canvas.drawPaint(paint)
                paint.shader = null
                paint.color = Color.rgb(255, 229, 171)
                canvas.drawCircle(w * random.nextFloat(), h * random.nextFloat() * .52f, minOf(w, h) / 8f, paint)
                repeat(5) { layer ->
                    paint.color = tint(110f + layer * 11f, .88f - layer * .14f)
                    val ridge = Path().apply {
                        moveTo(0f, h)
                        for (step in 0..30) {
                            lineTo(w * step / 30, h * (.31f + layer * .11f + random.nextFloat() * .19f))
                        }
                        lineTo(w, h)
                        close()
                    }
                    canvas.drawPath(ridge, paint)
                }
                // Vary detail density as well as geometry, colour and JPEG quality.
                repeat(40 + index % 12 * 90) {
                    paint.color = Color.argb(random.nextInt(30, 140), 255, 245, 198)
                    val x = random.nextFloat() * w
                    val y = random.nextFloat() * h
                    canvas.drawRect(x, y, x + w * .005f, y + h * .006f, paint)
                }
                paint.textSize = minOf(w, h) * .1f
                paint.color = Color.WHITE
                canvas.drawText("#$index", w * .04f, h * .94f, paint)
            }
            val format = when (extension) {
                "png" -> Bitmap.CompressFormat.PNG
                "webp" -> Bitmap.CompressFormat.WEBP_LOSSY
                else -> Bitmap.CompressFormat.JPEG
            }
            val bytes = ByteArrayOutputStream()
            check(bitmap.compress(format, 72 + index % 24, bytes))
            return bytes.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
