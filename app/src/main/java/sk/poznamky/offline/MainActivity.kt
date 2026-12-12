package sk.poznamky.offline

import android.Manifest
import android.app.DatePickerDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Reminder.createChannel(this)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { NotesApp() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesApp() {
    val context = LocalContext.current
    val store = remember { NoteStore(context) }
    var notes by remember { mutableStateOf(store.load().sortedByDescending { it.savedAt }) }
    var editing by remember { mutableStateOf<Note?>(null) }
    var draft by remember { mutableStateOf("") }
    var reminderOn by remember { mutableStateOf(false) }
    var reminderDate by remember { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<Note?>(null) }

    fun persist(note: Note) {
        val now = System.currentTimeMillis()
        val updatedNote = note.copy(savedAt = now)
        val updated = notes.filterNot { it.id == updatedNote.id } + updatedNote
        notes = updated.sortedByDescending { it.savedAt }
        store.save(updated)
        Reminder.schedule(context, updatedNote)
    }
    fun openNew() {
        val now = System.currentTimeMillis()
        editing = Note(id = now, text = "", savedAt = now)
        draft = ""; reminderOn = false; reminderDate = null
    }
    fun openNote(note: Note) {
        editing = note; draft = note.text
        reminderOn = note.reminderEnabled; reminderDate = note.reminderDate
    }
    fun saveCurrent() {
        val current = editing ?: return
        if (draft.isNotBlank()) persist(current.copy(text = draft.trimEnd(), reminderEnabled = reminderOn, reminderDate = reminderDate))
        else if (current.text.isNotBlank()) persist(current.copy(text = draft, reminderEnabled = reminderOn, reminderDate = reminderDate))
        editing = null
    }
    BackHandler(enabled = editing != null) { saveCurrent() }

    MaterialTheme(colorScheme = lightColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF496B91), secondary = androidx.compose.ui.graphics.Color(0xFF6D879F), background = androidx.compose.ui.graphics.Color(0xFFF6F8FB))) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (editing == null) "Moje poznámky" else "Poznámka", fontWeight = FontWeight.SemiBold) },
                    navigationIcon = { if (editing != null) IconButton(onClick = { saveCurrent() }) { Icon(Icons.Default.ArrowBack, "Späť") } }
                )
            },
            floatingActionButton = { if (editing == null) FloatingActionButton(onClick = { openNew() }) { Icon(Icons.Default.Add, "Pridať") } }
        ) { padding ->
            if (editing == null) {
                if (notes.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Zatiaľ nemáš žiadne poznámky", style = MaterialTheme.typography.titleMedium)
                            Text("Ťukni na + a vytvor prvú úlohu.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(notes, key = { it.id }) { note ->
                        val firstLine = note.firstLineText()
                        val secondLine = note.secondaryMetaText()
                        Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().clickable { openNote(note) }) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = firstLine,
                                        fontWeight = FontWeight.Bold,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = secondLine,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (note.reminderEnabled) Icon(Icons.Default.NotificationsActive, contentDescription = "Upozornenie", tint = MaterialTheme.colorScheme.primary)
                                IconButton(onClick = { deleteTarget = note }) { Icon(Icons.Default.Delete, "Vymazať", tint = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 8.dp)) {
                    OutlinedTextField(
                        value = draft, onValueChange = { draft = it },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        placeholder = { Text("Napíš poznámku...\n\nPrvý riadok bude názov úlohy.") },
                        shape = RoundedCornerShape(14.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Card(shape = RoundedCornerShape(14.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.NotificationsActive, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text("Upozornenie", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                Switch(checked = reminderOn, onCheckedChange = { reminderOn = it })
                            }
                            if (reminderOn) {
                                OutlinedButton(
                                    onClick = {
                                        val initial = reminderDate?.let { LocalDate.parse(it) } ?: LocalDate.now().plusDays(1)
                                        DatePickerDialog(context, { _, y, m, d -> reminderDate = LocalDate.of(y, m + 1, d).toString() },
                                            initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text(reminderDate?.let { "Dátum úlohy: ${formatDate(it)}" } ?: "Vybrať dátum úlohy") }
                                Text("Telefón upozorní deň vopred o 8:00 ráno.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (reminderDate != null && LocalDate.parse(reminderDate).isBefore(LocalDate.now().plusDays(1))) {
                                    Text("Vyber dátum aspoň na zajtra, aby bolo možné upozornenie nastaviť.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Poznámka sa uloží po stlačení šípky späť.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (deleteTarget != null) {
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text("Vymazať poznámku?") },
                text = { Text("Táto poznámka sa odstráni z telefónu.") },
                confirmButton = { TextButton(onClick = {
                    val target = deleteTarget!!
                    Reminder.cancel(context, target.id)
                    notes = notes.filterNot { it.id == target.id }; store.save(notes); deleteTarget = null
                }) { Text("Vymazať") } },
                dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Zrušiť") } }
            )
        }
    }
}

private fun Note.firstLineText(): String {
    val firstNonEmptyLine = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
    return firstNonEmptyLine ?: title.ifBlank { "Bez názvu" }
}

private fun Note.secondaryMetaText(): String {
    val saved = formatSavedDateTime(savedAt)
    return if (reminderEnabled && reminderDate != null) {
        "Uložené: $saved • Upozornenie: ${formatDate(reminderDate!!)} (deň vopred 8:00)"
    } else {
        "Uložené: $saved"
    }
}

private fun formatSavedDateTime(millis: Long): String {
    val formatter = DateTimeFormatter.ofPattern("d. M. yyyy HH:mm")
    return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(formatter)
}

private fun formatDate(value: String): String = try {
    LocalDate.parse(value).format(DateTimeFormatter.ofPattern("d. M. yyyy"))
} catch (_: Exception) { value }
