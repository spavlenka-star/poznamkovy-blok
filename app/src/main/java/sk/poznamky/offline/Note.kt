package sk.poznamky.offline

data class Note(
    val id: Long,
    val text: String,
    val reminderDate: String? = null,
    val reminderEnabled: Boolean = false,
    val done: Boolean = false
) {
    val title: String get() = text.lineSequence().firstOrNull()?.ifBlank { "Nová poznámka" } ?: "Nová poznámka"
    val preview: String get() = text.lineSequence().drop(1).firstOrNull()?.takeIf { it.isNotBlank() } ?: text.lineSequence().firstOrNull().orEmpty()
}
