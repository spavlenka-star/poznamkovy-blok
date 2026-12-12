package sk.poznamky.offline

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

data class SyncBundle(
    val notes: List<Note> = emptyList(),
    val deleted: Map<Long, Long> = emptyMap()
)

class NoteStore(context: Context) {
    private val prefs = context.getSharedPreferences("offline_notes", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun load(): MutableList<Note> {
        val raw = prefs.getString("notes", "[]") ?: "[]"
        return try {
            gson.fromJson(raw, object : TypeToken<MutableList<Note>>() {}.type) ?: mutableListOf()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun save(notes: List<Note>) {
        prefs.edit().putString("notes", gson.toJson(notes)).apply()
    }

    fun loadDeleted(): MutableMap<Long, Long> {
        val raw = prefs.getString("deleted_notes", "{}") ?: "{}"
        return try {
            gson.fromJson(raw, object : TypeToken<MutableMap<Long, Long>>() {}.type) ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    fun saveDeleted(deleted: Map<Long, Long>) {
        prefs.edit().putString("deleted_notes", gson.toJson(deleted)).apply()
    }

    fun recordDeletion(id: Long, deletedAt: Long = System.currentTimeMillis()) {
        val current = loadDeleted()
        current[id] = deletedAt
        saveDeleted(current)
    }

    fun clearDeletion(id: Long) {
        val current = loadDeleted()
        if (current.remove(id) != null) {
            saveDeleted(current)
        }
    }

    fun exportBundle(): SyncBundle = SyncBundle(
        notes = load(),
        deleted = loadDeleted()
    )
}
