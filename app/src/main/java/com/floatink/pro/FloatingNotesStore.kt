package com.floatink.pro

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedNote(
    val id: Long,
    var content: String,
    val createdAt: Long,
    var updatedAt: Long,
    var deletedAt: Long = 0L // 0 = active, >0 = in Bin
)

object FloatingNotesStore {
    private const val PREF = "floatink_notes_store"
    private const val KEY_LIST = "notes_json"
    private const val BIN_RETENTION_MS = 30L * 24L * 60L * 60L * 1000L

    private fun loadAll(ctx: Context): MutableList<SavedNote> {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_LIST, "[]") ?: "[]"
        val out = mutableListOf<SavedNote>()
        val now = System.currentTimeMillis()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val delAt = o.optLong("deletedAt", 0L)
                // Auto-purge items older than 30 days in Bin
                if (delAt > 0L && (now - delAt) > BIN_RETENTION_MS) continue
                out.add(
                    SavedNote(
                        id = o.getLong("id"),
                        content = o.optString("content", ""),
                        createdAt = o.optLong("createdAt", now),
                        updatedAt = o.optLong("updatedAt", now),
                        deletedAt = delAt
                    )
                )
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun saveAll(ctx: Context, list: List<SavedNote>) {
        val arr = JSONArray()
        for (n in list) {
            arr.put(
                JSONObject().apply {
                    put("id", n.id)
                    put("content", n.content)
                    put("createdAt", n.createdAt)
                    put("updatedAt", n.updatedAt)
                    put("deletedAt", n.deletedAt)
                }
            )
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_LIST, arr.toString())
            .apply()
    }

    fun getActiveNotes(ctx: Context): List<SavedNote> =
        loadAll(ctx).filter { it.deletedAt == 0L }.sortedByDescending { it.updatedAt }

    fun getBinNotes(ctx: Context): List<SavedNote> =
        loadAll(ctx).filter { it.deletedAt > 0L }.sortedByDescending { it.deletedAt }

    fun saveOrUpdate(ctx: Context, id: Long?, text: String): SavedNote {
        val clean = text.trim()
        val list = loadAll(ctx)
        val now = System.currentTimeMillis()
        val existing = if (id != null && id > 0L) list.find { it.id == id } else null
        if (existing != null) {
            existing.content = clean
            existing.updatedAt = now
            saveAll(ctx, list)
            return existing
        }
        val created = SavedNote(id = now, content = clean, createdAt = now, updatedAt = now, deletedAt = 0L)
        list.add(0, created)
        saveAll(ctx, list)
        return created
    }

    fun moveToBin(ctx: Context, id: Long) {
        val list = loadAll(ctx)
        val n = list.find { it.id == id } ?: return
        n.deletedAt = System.currentTimeMillis()
        saveAll(ctx, list)
    }

    fun restoreFromBin(ctx: Context, id: Long) {
        val list = loadAll(ctx)
        val n = list.find { it.id == id } ?: return
        n.deletedAt = 0L
        n.updatedAt = System.currentTimeMillis()
        saveAll(ctx, list)
    }

    fun deletePermanently(ctx: Context, id: Long) {
        val list = loadAll(ctx).filterNot { it.id == id }
        saveAll(ctx, list)
    }
}
