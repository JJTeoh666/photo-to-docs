package com.jjteo.phototodocs.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.jjteo.phototodocs.data.PhotoFiles
import com.jjteo.phototodocs.data.CropBounds
import java.io.File
import org.json.JSONObject
import org.json.JSONArray

/** Coordinates describe the padded image actually shown to Qwen, not the source file. */
internal data class QwenPhotoGeometry(val width: Int, val height: Int) {
    init { require(width > 0 && height > 0) }
    val scale = minOf(512f / width, 512f / height)
    val left = (512 - width * scale) / 2
    val top = (512 - height * scale) / 2
    fun sourceBounds(box: List<Float>): CropBounds {
        require(box.size == 4 && box.all { it.isFinite() && it in 0f..1000f } && box[2] > box[0] && box[3] > box[1]) { "Qwen returned an invalid diagram boundary. Retry or select the diagram manually." }
        return CropBounds(
            ((box[0] * .512f - left) / (width * scale)).coerceIn(0f, 1f),
            ((box[1] * .512f - top) / (height * scale)).coerceIn(0f, 1f),
            ((box[2] * .512f - left) / (width * scale)).coerceIn(0f, 1f),
            ((box[3] * .512f - top) / (height * scale)).coerceIn(0f, 1f),
        )
    }
    fun mapJson(raw: String): String {
        val json = JSONObject(raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
        val blocks = json.getJSONArray("blocks")
        require(blocks.length() <= 200) { "Too many diagram regions. Try a smaller crop." }
        for (i in 0 until blocks.length()) {
            val block = blocks.getJSONObject(i)
            if (block.optString("type") == "diagram") {
                val box = block.getJSONArray("box")
                require(box.length() == 4) { "Invalid diagram boundary." }
                val mapped = sourceBounds((0..3).map { box.getDouble(it).toFloat() })
                block.put("box", JSONArray(listOf(mapped.left * 1000, mapped.top * 1000, mapped.right * 1000, mapped.bottom * 1000)))
            }
        }
        return json.toString()
    }
}

internal class QwenPhoto private constructor(val file: File, val geometry: QwenPhotoGeometry) : AutoCloseable {
    override fun close() { file.delete() }
    companion object {
        fun prepare(context: Context, source: File): QwenPhoto {
            val original = PhotoFiles.readBitmap(source, 1600)
            val output = File.createTempFile("qwen-vision-", ".jpg", context.cacheDir)
            var square: Bitmap? = null
            try {
                val g = QwenPhotoGeometry(original.width, original.height)
                square = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
                Canvas(square).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(original, null, RectF(g.left, g.top, 512 - g.left, 512 - g.top), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                }
                output.outputStream().use { check(square.compress(Bitmap.CompressFormat.JPEG, 95, it)) { "Could not prepare the Qwen photo." } }
                return QwenPhoto(output, g)
            } catch (failure: Throwable) { output.delete(); throw failure }
            finally { original.recycle(); square?.recycle() }
        }
    }
}
