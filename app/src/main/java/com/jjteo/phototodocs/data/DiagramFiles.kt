package com.jjteo.phototodocs.data

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

/** Immutable assets keep accepted diagrams independent of photo edits and source undo. */
class DiagramFiles(private val context: Context) {
    fun directory(noteId: String): File {
        require(noteId.matches(Regex("[a-zA-Z0-9-]{1,80}")))
        return File(context.filesDir, "diagrams/$noteId")
    }
    fun file(noteId: String, name: String): File {
        require(name.matches(Regex("[a-zA-Z0-9-]{1,100}\\.jpg")))
        return File(directory(noteId), name)
    }
    fun create(noteId: String, candidate: DiagramCandidate, sourceName: String? = null): NoteDiagram {
        require(candidate.id.matches(Regex("[a-zA-Z0-9-]{1,80}")))
        val folder = directory(noteId).apply { check(mkdirs() || isDirectory) }
        val snapshotName = sourceName ?: "${candidate.id}-source.jpg"
        val snapshot = file(noteId, snapshotName)
        val imageName = "${UUID.randomUUID()}.jpg"
        val image = file(noteId, imageName)
        try {
            if (sourceName == null) File(candidate.sourcePath).copyTo(snapshot, overwrite = false)
            val bitmap = PhotoFiles.readBitmap(snapshot, 2800)
            try {
                val b = candidate.bounds
                val x = (b.left * bitmap.width).roundToInt().coerceIn(0, bitmap.width - 1)
                val y = (b.top * bitmap.height).roundToInt().coerceIn(0, bitmap.height - 1)
                val width = ((b.right - b.left) * bitmap.width).roundToInt().coerceIn(1, bitmap.width - x)
                val height = ((b.bottom - b.top) * bitmap.height).roundToInt().coerceIn(1, bitmap.height - y)
                val cropped = Bitmap.createBitmap(bitmap, x, y, width, height)
                try {
                    image.outputStream().use { check(cropped.compress(Bitmap.CompressFormat.JPEG, 94, it)) }
                } finally { if (cropped !== bitmap) cropped.recycle() }
                return NoteDiagram(candidate.id, candidate.caption, imageName, snapshotName, b, width, height)
            } finally { bitmap.recycle() }
        } catch (e: Throwable) {
            image.delete()
            if (sourceName == null) snapshot.delete()
            if (folder.listFiles().isNullOrEmpty()) folder.delete()
            throw e
        }
    }
    fun discard(noteId: String, diagram: NoteDiagram, includeSource: Boolean = true) {
        file(noteId, diagram.imageName).delete()
        if (includeSource) file(noteId, diagram.sourceName).delete()
    }
    fun deleteNote(noteId: String) {
        val folder = directory(noteId)
        folder.listFiles().orEmpty().filter { it.isFile }.forEach { it.delete() }
        folder.delete()
    }
    /** Only sweep successfully decoded notes; a damaged note's recovery assets are kept. */
    fun cleanUncommitted(notes: List<NoteDocument>) {
        notes.forEach { note ->
            val keep = note.diagrams.flatMap { listOf(it.imageName, it.sourceName) }.toSet()
            directory(note.id).listFiles().orEmpty().filter { it.isFile && it.name !in keep }.forEach { it.delete() }
        }
    }
}
