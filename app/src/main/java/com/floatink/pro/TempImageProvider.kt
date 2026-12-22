package com.floatink.pro

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class TempImageProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.floatink.pro.tempimg"
        private const val SUBDIR = "shared_images"
        private const val MAX_TEMP_FILES = 6

        fun getSharedDir(context: Context): File {
            val dir = File(context.cacheDir, SUBDIR)
            if (!dir.exists()) {
                dir.mkdirs()
            }
            return dir
        }

        fun getUriForFile(file: File): Uri {
            return Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(file.name)
                .build()
        }

        fun saveBitmapAsTempPng(context: Context, bitmap: Bitmap, prefix: String = "gimg"): Uri? {
            return try {
                val dir = getSharedDir(context)
                val safePrefix = prefix.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "gimg" }
                val file = File(dir, "${safePrefix}_${System.currentTimeMillis()}.png")
                FileOutputStream(file).use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        return null
                    }
                    out.flush()
                }
                cleanOldFiles(dir, MAX_TEMP_FILES)
                getUriForFile(file)
            } catch (_: Throwable) {
                null
            }
        }

        fun copyUriToTempFile(context: Context, sourceUri: Uri, prefix: String = "clip"): Uri? {
            return try {
                val resolver = context.contentResolver
                val mime = resolver.getType(sourceUri)?.lowercase(Locale.US).orEmpty()
                val ext = when {
                    mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
                    mime.contains("webp") -> "webp"
                    else -> "png"
                }
                val dir = getSharedDir(context)
                val safePrefix = prefix.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "clip" }
                val dest = File(dir, "${safePrefix}_${System.currentTimeMillis()}.$ext")
                val copied = resolver.openInputStream(sourceUri)?.use { input ->
                    FileOutputStream(dest).use { output ->
                        val buf = ByteArray(16384)
                        var total = 0L
                        val maxBytes = 20L * 1024L * 1024L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > maxBytes) return null
                            output.write(buf, 0, read)
                        }
                        output.flush()
                        total > 0L
                    }
                } ?: false
                if (!copied) {
                    try { dest.delete() } catch (_: Throwable) {}
                    return null
                }
                cleanOldFiles(dir, MAX_TEMP_FILES)
                getUriForFile(dest)
            } catch (_: Throwable) {
                null
            }
        }

        private fun cleanOldFiles(dir: File, keepCount: Int) {
            try {
                val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
                val removeCount = files.size - keepCount
                if (removeCount > 0) {
                    for (i in 0 until removeCount) {
                        try { files[i].delete() } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }

        private fun resolveMimeType(fileName: String): String {
            val lower = fileName.lowercase(Locale.US)
            return when {
                lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
                lower.endsWith(".webp") -> "image/webp"
                else -> "image/png"
            }
        }
    }

    override fun onCreate(): Boolean = true

    private fun resolveSafeFile(uri: Uri): File? {
        val ctx = context ?: return null
        val seg = uri.lastPathSegment ?: return null
        if (seg.isEmpty() || seg.contains("..") || seg.contains("/") || seg.contains("\\")) {
            return null
        }
        return try {
            val dir = getSharedDir(ctx)
            val target = File(dir, seg)
            val dirPath = dir.canonicalPath + File.separator
            val filePath = target.canonicalPath
            if (filePath.startsWith(dirPath) && target.exists() && target.isFile) {
                target
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val file = resolveSafeFile(uri) ?: return null
        val cols = projection ?: arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE
        )
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { null }
        for (i in cols.indices) {
            row[i] = when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                MediaStore.MediaColumns.MIME_TYPE -> resolveMimeType(file.name)
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun getType(uri: Uri): String? {
        val file = resolveSafeFile(uri) ?: return null
        return resolveMimeType(file.name)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val file = resolveSafeFile(uri) ?: return null
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: Throwable) {
            null
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

