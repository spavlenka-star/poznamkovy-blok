package sk.poznamky.offline

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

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
}
