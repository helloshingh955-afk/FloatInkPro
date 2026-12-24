package com.floatink.pro

import android.content.Context
import java.io.File

data class SavedNoteFile(
    val id: String,
    val file: File,
    val content: String,
    val updatedAt: Long,
    val inBin: Boolean
)

object FloatingNotesStore {
    private fun notesDir(ctx: Context): File =
        File(ctx.filesDir, "SavedNotes").apply { if (!exists()) mkdirs() }

    private fun binDir(ctx: Context): File =
        File(notesDir(ctx), "Bin").apply { if (!exists()) mkdirs() }

    fun saveNote(ctx: Context, id: String?, text: String): SavedNoteFile {
        val clean = text.trim()
        val noteId = if (!id.isNullOrBlank()) id else "note_${System.currentTimeMillis()}"
        val f = File(notesDir(ctx), "$noteId.txt")
        f.writeText(clean, Charsets.UTF_8)
        return SavedNoteFile(noteId, f, clean, f.lastModified(), false)
    }

    fun getActiveNotes(ctx: Context): List<SavedNoteFile> =
        notesDir(ctx).listFiles { f -> f.isFile && f.extension == "txt" }
            ?.map {
                SavedNoteFile(
                    id = it.nameWithoutExtension,
                    file = it,
                    content = try { it.readText(Charsets.UTF_8) } catch (_: Throwable) { "" },
                    updatedAt = it.lastModified(),
                    inBin = false
                )
            }
            ?.sortedByDescending { it.updatedAt }
            ?: emptyList()

    fun getBinNotes(ctx: Context): List<SavedNoteFile> =
        binDir(ctx).listFiles { f -> f.isFile && f.extension == "txt" }
            ?.map {
                SavedNoteFile(
                    id = it.nameWithoutExtension,
                    file = it,
                    content = try { it.readText(Charsets.UTF_8) } catch (_: Throwable) { "" },
                    updatedAt = it.lastModified(),
                    inBin = true
                )
            }
            ?.sortedByDescending { it.updatedAt }
            ?: emptyList()

    fun moveToBin(ctx: Context, id: String): Boolean {
        val src = File(notesDir(ctx), "$id.txt")
        if (!src.exists()) return false
        val dst = File(binDir(ctx), "$id.txt")
        return src.renameTo(dst)
    }

    fun restoreFromBin(ctx: Context, id: String): Boolean {
        val src = File(binDir(ctx), "$id.txt")
        if (!src.exists()) return false
        val dst = File(notesDir(ctx), "$id.txt")
        return src.renameTo(dst)
    }

    fun deletePermanently(ctx: Context, id: String): Boolean {
        val binFile = File(binDir(ctx), "$id.txt")
        val actFile = File(notesDir(ctx), "$id.txt")
        return (if (binFile.exists()) binFile.delete() else false) ||
            (if (actFile.exists()) actFile.delete() else false)
    }
}
