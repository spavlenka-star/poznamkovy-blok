package sk.poznamky.offline

import android.Manifest
import android.app.Activity
import android.app.DatePickerDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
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

private class WifiSyncServer(
    private val port: Int,
    private val onGetBundle: () -> SyncBundle,
    private val onPostBundle: (SyncBundle) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private var thread: Thread? = null
    private val gson = Gson()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun start() {
        if (thread != null) return
        thread = Thread {
            try {
                val socket = ServerSocket(port)
                serverSocket = socket
                while (!socket.isClosed) {
                    val client = socket.accept()
                    Thread { handleClient(client) }.start()
                }
            } catch (_: Exception) {
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        thread = null
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            var contentLength = 0
            while (true) {
                val line = reader.readLine()
                if (line == null || line.isEmpty()) break
                if (line.lowercase().startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            val bodyChars = CharArray(contentLength)
            var totalRead = 0
            while (totalRead < contentLength) {
                val r = reader.read(bodyChars, totalRead, contentLength - totalRead)
                if (r <= 0) break
                totalRead += r
            }
            val body = String(bodyChars, 0, totalRead)

            when {
                method == "GET" && path.startsWith("/notes") -> {
                    val json = gson.toJson(onGetBundle())
                    sendHttpResponse(sock, 200, "OK", json)
                }
                method == "POST" && path.startsWith("/notes") -> {
                    val incoming = gson.fromJson(body, SyncBundle::class.java) ?: SyncBundle()
                    mainHandler.post { onPostBundle(incoming) }
                    sendHttpResponse(sock, 200, "OK", """{"status":"ok"}""")
                }
                else -> {
                    sendHttpResponse(sock, 404, "Not Found", """{"error":"Not found"}""")
                }
            }
        }
    }

    private fun sendHttpResponse(socket: Socket, code: Int, statusText: String, jsonBody: String) {
        val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)
        writer.write("HTTP/1.1 $code $statusText\r\n")
        writer.write("Content-Type: application/json; charset=utf-8\r\n")
        writer.write("Content-Length: ${bytes.size}\r\n")
        writer.write("Connection: close\r\n\r\n")
        writer.write(jsonBody)
        writer.flush()
    }
}

private class NsdAdvertiser(
    context: Context,
    private val serviceName: String,
    private val serviceType: String = "_poznamkysync._tcp.",
    private val port: Int
) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var registeredName: String? = null
    private var isRegistered = false

    private val registrationListener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
            registeredName = serviceInfo.serviceName
            isRegistered = true
        }
        override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { isRegistered = false }
        override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
            isRegistered = false
            registeredName = null
        }
        override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { isRegistered = false }
    }

    fun start() {
        if (isRegistered) return
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager.createMulticastLock("PoznamkyMulticastLock").apply {
                    setReferenceCounted(false)
                }
            }
            multicastLock?.acquire()
        } catch (_: Exception) { }

        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = this@NsdAdvertiser.serviceName
            this.serviceType = this@NsdAdvertiser.serviceType
            this.port = this@NsdAdvertiser.port
        }
        try {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener)
        } catch (_: Exception) { }
    }

    fun stop() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) { }
        if (!isRegistered) return
        try {
            nsdManager.unregisterService(registrationListener)
        } catch (_: Exception) { }
        isRegistered = false
    }
}

private fun getLocalIpv4Address(): String? {
    return try {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        while (interfaces.hasMoreElements()) {
            val intf = interfaces.nextElement()
            if (!intf.isUp || intf.isLoopback) continue
            val addresses = intf.inetAddresses
            while (addresses.hasMoreElements()) {
                val addr = addresses.nextElement()
                if (!addr.isLoopbackAddress && addr is Inet4Address) {
                    return addr.hostAddress
                }
            }
        }
        null
    } catch (_: Exception) {
        null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesApp() {
    val context = LocalContext.current
    val store = remember { NoteStore(context) }
    var notes by remember { mutableStateOf(store.load().sortedByDescending { it.savedAt }) }
    var editing by remember { mutableStateOf<Note?>(null) }
    var isNewNote by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var reminderOn by remember { mutableStateOf(false) }
    var reminderTwoDays by remember { mutableStateOf(false) }
    var reminderDate by remember { mutableStateOf<String?>(null) }
    var addToCalendar by remember { mutableStateOf(false) }
    var pendingCalendarNote by remember { mutableStateOf<Note?>(null) }
    var deleteTarget by remember { mutableStateOf<Note?>(null) }

    var wifiSyncOn by remember { mutableStateOf(false) }
    val localIp = remember(wifiSyncOn) { getLocalIpv4Address() }
    val syncPort = 8765
    val serviceName = "PoznamkyMobil"
    val serviceType = "_poznamkysync._tcp."

    // --- Zvukový záznam (stavy) ---
    var isRecording by remember { mutableStateOf(false) }
    var recordingPath by remember { mutableStateOf<String?>(null) }
    var mediaRecorder by remember { mutableStateOf<MediaRecorder?>(null) }
    var playingPath by remember { mutableStateOf<String?>(null) }
    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    val calendarPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants: Map<String, Boolean> ->
        val granted = (grants[Manifest.permission.WRITE_CALENDAR] == true) ||
            (grants[Manifest.permission.READ_CALENDAR] == true)
        val targetNote = pendingCalendarNote
        pendingCalendarNote = null
        if (granted && targetNote != null && !targetNote.reminderDate.isNullOrBlank()) {
            writeNoteToCalendar(context, targetNote, targetNote.reminderDate!!)
            val updatedList = notes.map {
                if (it.id == targetNote.id) it.copy(calendarSynced = true) else it
            }
            notes = updatedList
            store.save(updatedList)
        } else if (targetNote != null) {
            Toast.makeText(context, "Povolenie pre kalendár nebolo udelené.", Toast.LENGTH_SHORT).show()
        }
    }

    val syncServer = remember {
        WifiSyncServer(
            port = syncPort,
            onGetBundle = { store.exportBundle() },
            onPostBundle = { incoming ->
                val existingById = notes.associateBy { it.id }
                val processedNotes = incoming.notes.map { rawNote ->
                    val parsedDate = parseSafeDate(rawNote.reminderDate)
                    val note = if (parsedDate != null) {
                        rawNote.copy(reminderDate = parsedDate.toString())
                    } else {
                        rawNote
                    }

                    val oldNote = existingById[note.id]
                    val alreadySyncedInPhone = oldNote?.calendarSynced == true && oldNote.reminderDate == note.reminderDate

                    if (
                        note.addToCalendar &&
                        !alreadySyncedInPhone &&
                        note.reminderEnabled &&
                        !note.reminderDate.isNullOrBlank()
                    ) {
                        val hasWrite = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.WRITE_CALENDAR
                        ) == PackageManager.PERMISSION_GRANTED
                        val hasRead = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.READ_CALENDAR
                        ) == PackageManager.PERMISSION_GRANTED

                        if (hasWrite && hasRead) {
                            writeNoteToCalendar(context, note, note.reminderDate!!)
                            note.copy(calendarSynced = true)
                        } else {
                            pendingCalendarNote = note
                            calendarPermissionLauncher.launch(
                                arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                            )
                            note
                        }
                    } else {
                        note
                    }
                }

                val mergedNotes = processedNotes.sortedByDescending { it.savedAt }
                store.save(mergedNotes)
                store.saveDeleted(incoming.deleted)
                notes = mergedNotes
                mergedNotes.forEach { Reminder.schedule(context, it) }
                incoming.deleted.keys.forEach { deletedId -> Reminder.cancel(context, deletedId) }
                Toast.makeText(context, "Synchronizované s PC.", Toast.LENGTH_SHORT).show()
            }
        )
    }

    val nsdAdvertiser = remember {
        NsdAdvertiser(
            context = context,
            serviceName = serviceName,
            serviceType = serviceType,
            port = syncPort
        )
    }

    DisposableEffect(wifiSyncOn) {
        if (wifiSyncOn) {
            syncServer.start()
            nsdAdvertiser.start()
        } else {
            nsdAdvertiser.stop()
            syncServer.stop()
        }
        onDispose {
            nsdAdvertiser.stop()
            syncServer.stop()
        }
    }

    // Cleanup prehrávania/nahrávania pri odchode
    DisposableEffect(Unit) {
        onDispose {
            try { mediaPlayer?.release() } catch (_: Exception) {}
            mediaPlayer = null
            playingPath = null
            try { mediaRecorder?.release() } catch (_: Exception) {}
            mediaRecorder = null
        }
    }

    // ---------- Lokálne funkcie (definované pred voiceLauncher) ----------

    fun persist(note: Note, createNewTimestamp: Boolean) {
        val now = System.currentTimeMillis()
        val existingSavedAt = notes.firstOrNull { it.id == note.id }?.savedAt
        val finalSavedAt = when {
            existingSavedAt != null && existingSavedAt > 0L -> existingSavedAt
            createNewTimestamp || note.savedAt <= 0L -> now
            else -> note.savedAt
        }

        val wantCalendar = addToCalendar && note.reminderEnabled && !note.reminderDate.isNullOrBlank()
        val shouldWriteCalendar = wantCalendar && !note.calendarSynced

        val updatedNote = note.copy(
            savedAt = finalSavedAt,
            updatedAt = now,
            addToCalendar = wantCalendar,
            calendarSynced = if (wantCalendar) note.calendarSynced else false
        )
        store.clearDeletion(updatedNote.id)
        var finalNote = updatedNote

        if (shouldWriteCalendar) {
            val hasWrite = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
            val hasRead = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
            if (hasWrite && hasRead) {
                writeNoteToCalendar(context, updatedNote, updatedNote.reminderDate!!)
                finalNote = updatedNote.copy(calendarSynced = true)
            } else {
                pendingCalendarNote = updatedNote
                calendarPermissionLauncher.launch(
                    arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                )
            }
        }

        val updated = notes.filterNot { it.id == finalNote.id } + finalNote
        notes = updated.sortedByDescending { it.savedAt }
        store.save(updated)
        Reminder.schedule(context, finalNote)
    }

    fun openNew() {
        val now = System.currentTimeMillis()
        editing = Note(id = now, text = "", savedAt = now, updatedAt = now)
        isNewNote = true
        draft = ""
        reminderOn = false
        reminderTwoDays = false
        reminderDate = null
        addToCalendar = false
    }

    fun openNote(note: Note) {
        editing = note
        isNewNote = false
        draft = note.text
        reminderOn = note.reminderEnabled
        reminderTwoDays = note.reminderTwoDaysBefore
        reminderDate = parseSafeDate(note.reminderDate)?.toString() ?: note.reminderDate
        addToCalendar = note.addToCalendar
    }

    fun saveCurrent() {
        val current = editing ?: return
        val normalizedDate = if (reminderOn) reminderDate else null
        val normalizedTwoDays = if (reminderOn) reminderTwoDays else false
        if (draft.isNotBlank()) {
            persist(
                current.copy(
                    text = draft.trimEnd(),
                    reminderEnabled = reminderOn,
                    reminderTwoDaysBefore = normalizedTwoDays,
                    reminderDate = normalizedDate
                ),
                createNewTimestamp = isNewNote
            )
        } else if (current.text.isNotBlank()) {
            persist(
                current.copy(
                    text = draft,
                    reminderEnabled = reminderOn,
                    reminderTwoDaysBefore = normalizedTwoDays,
                    reminderDate = normalizedDate
                ),
                createNewTimestamp = isNewNote
            )
        }
        editing = null
    }

    // ---------- Zvukový záznam (funkcie) ----------
    // DÔLEŽITÉ: startRecordingInternal() musí byť PRED audioPermissionLauncher,
    // pretože launcher ho volá vo svojom callbacku.

    fun startRecordingInternal() {
        try {
            val file = File(context.filesDir, "voice_${System.currentTimeMillis()}.m4a")
            val recorder = MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder
            recordingPath = file.absolutePath
            isRecording = true
            Toast.makeText(context, "Nahrávam…", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(context, "Chyba pri štarte nahrávania: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startRecordingInternal()
        } else {
            Toast.makeText(context, "Bez povolenia mikrofónu sa nedá nahrávať.", Toast.LENGTH_SHORT).show()
        }
    }

    fun startRecording() {
        if (isRecording) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            startRecordingInternal()
        }
    }

    fun stopRecording() {
        val recorder = mediaRecorder ?: return
        try {
            recorder.stop()
        } catch (_: Exception) {
        }
        try {
            recorder.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null
        isRecording = false

        val path = recordingPath
        if (path != null && File(path).exists() && File(path).length() > 0) {
            val now = System.currentTimeMillis()
            val newNote = Note(
                id = now,
                text = "Zvukový záznam",
                savedAt = now,
                updatedAt = now,
                audioPath = path
            )
            val updated = notes + newNote
            notes = updated.sortedByDescending { it.savedAt }
            store.save(updated)
            Reminder.schedule(context, newNote)
            Toast.makeText(context, "Záznam uložený.", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "Nahrávanie zlyhalo.", Toast.LENGTH_SHORT).show()
        }
        recordingPath = null
    }

    fun togglePlay(path: String) {
        if (playingPath == path) {
            try { mediaPlayer?.stop() } catch (_: Exception) {}
            try { mediaPlayer?.release() } catch (_: Exception) {}
            mediaPlayer = null
            playingPath = null
        } else {
            try { mediaPlayer?.stop() } catch (_: Exception) {}
            try { mediaPlayer?.release() } catch (_: Exception) {}
            mediaPlayer = null
            playingPath = null
            try {
                val player = MediaPlayer().apply {
                    setDataSource(path)
                    prepare()
                    start()
                    setOnCompletionListener {
                        try { it.release() } catch (_: Exception) {}
                        mediaPlayer = null
                        playingPath = null
                    }
                }
                mediaPlayer = player
                playingPath = path
            } catch (e: Exception) {
                Toast.makeText(context, "Nepodarilo sa prehrať: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---------- Hlasové zadávanie (až teraz – má prístup k openNew/saveCurrent) ----------

    val voiceLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                if (editing == null) {
                    openNew()
                }
                draft = applyVoiceTranscriptToDraft(draft, spoken)
            } else {
                Toast.makeText(
                    context,
                    "Nerozumel som – skús hovoriť nahlas a zreteľne.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            Toast.makeText(context, "Nahrávanie bolo zrušené.", Toast.LENGTH_SHORT).show()
        }
    }

    fun startVoiceInput() {
        if (editing != null) {
            saveCurrent()
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "sk-SK")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Nadiktuj poznámku...")
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 5000L)
        }
        try {
            voiceLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(context, "V zariadení nie je dostupné rozpoznávanie reči.", Toast.LENGTH_SHORT).show()
        }
    }

    BackHandler(enabled = editing != null) { saveCurrent() }

    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = androidx.compose.ui.graphics.Color(0xFF496B91),
            secondary = androidx.compose.ui.graphics.Color(0xFF6D879F),
            background = androidx.compose.ui.graphics.Color(0xFFF6F8FB)
        )
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (editing == null) "Moje poznámky" else "Poznámka", fontWeight = FontWeight.SemiBold) },
                    navigationIcon = {
                        if (editing != null) {
                            IconButton(onClick = { saveCurrent() }) {
                                Icon(Icons.Default.ArrowBack, "Späť")
                            }
                        }
                    }
                )
            },
            floatingActionButtonPosition = FabPosition.Center,
            floatingActionButton = {
                if (editing == null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Vľavo – hlasové zadávanie (rozpoznávanie reči)
                        SmallFloatingActionButton(
                            onClick = { startVoiceInput() },
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        ) {
                            Icon(Icons.Default.Mic, "Hlasová poznámka")
                        }

                        // Stred – záznam zvuku
                        SmallFloatingActionButton(
                            onClick = {
                                if (isRecording) stopRecording() else startRecording()
                            },
                            containerColor = if (isRecording)
                                MaterialTheme.colorScheme.errorContainer
                            else
                                MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = if (isRecording)
                                MaterialTheme.colorScheme.onErrorContainer
                            else
                                MaterialTheme.colorScheme.onTertiaryContainer
                        ) {
                            Icon(
                                if (isRecording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                                if (isRecording) "Zastaviť nahrávanie" else "Nahrať zvuk"
                            )
                        }

                        // Vpravo – nová poznámka
                        SmallFloatingActionButton(
                            onClick = { openNew() },
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        ) {
                            Icon(Icons.Default.Add, "Pridať")
                        }
                    }
                }
            }
        ) { padding ->
            if (editing == null) {
                Column(Modifier.fillMaxSize().padding(padding)) {
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Sync, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text("Wi-Fi sync s PC", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                Switch(checked = wifiSyncOn, onCheckedChange = { wifiSyncOn = it })
                            }
                            if (wifiSyncOn) {
                                Text(
                                    text = "Názov v sieti: $serviceName • IP: ${localIp ?: "neznáma-ip"}:$syncPort",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    if (notes.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("Zatiaľ nemáš žiadne poznámky", style = MaterialTheme.typography.titleMedium)
                                Text("Ťukni na + a vytvor prvú úlohu.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    } else {
                        LazyColumn(
                            Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(notes, key = { it.id }) { note ->
                                val firstLine = note.firstLineText()
                                val secondLine = note.secondaryMetaText()
                                Card(
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth().clickable { openNote(note) }
                                ) {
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
                                        if (!note.audioPath.isNullOrBlank()) {
                                            Icon(
                                                Icons.Default.PlayArrow,
                                                contentDescription = "Zvukový záznam",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                        if (note.reminderEnabled) {
                                            Icon(
                                                Icons.Default.NotificationsActive,
                                                contentDescription = "Upozornenie",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                        IconButton(onClick = { deleteTarget = note }) {
                                            Icon(Icons.Default.Delete, "Vymazať", tint = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val audio = editing?.audioPath
                        if (!audio.isNullOrBlank()) {
                            val isPlaying = playingPath == audio
                            OutlinedButton(onClick = { togglePlay(audio) }) {
                                Icon(
                                    if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = null
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(if (isPlaying) "Zastaviť" else "Prehrať záznam")
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(onClick = { startVoiceInput() }) {
                            Icon(Icons.Default.Mic, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Hlasová poznámka")
                        }
                    }
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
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
                                Switch(
                                    checked = reminderOn,
                                    onCheckedChange = { enabled ->
                                        reminderOn = enabled
                                        if (!enabled) {
                                            reminderTwoDays = false
                                            addToCalendar = false
                                        }
                                    }
                                )
                            }
                            if (reminderOn) {
                                OutlinedButton(
                                    onClick = {
                                        val initial = parseSafeDate(reminderDate) ?: LocalDate.now().plusDays(1)
                                        DatePickerDialog(
                                            context,
                                            { _, y, m, d -> reminderDate = LocalDate.of(y, m + 1, d).toString() },
                                            initial.year,
                                            initial.monthValue - 1,
                                            initial.dayOfMonth
                                        ).show()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(reminderDate?.let { "Dátum úlohy: ${formatDate(it)}" } ?: "Vybrať dátum úlohy")
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Upozorniť aj 2 dni dopredu",
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Switch(checked = reminderTwoDays, onCheckedChange = { reminderTwoDays = it })
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Zapísať do kalendára s upozornením",
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Switch(
                                        checked = addToCalendar,
                                        onCheckedChange = { checked ->
                                            addToCalendar = checked
                                            if (checked && editing != null) {
                                                editing = editing!!.copy(calendarSynced = false)
                                            }
                                        }
                                    )
                                }
                                val infoText = if (reminderTwoDays) {
                                    "Upozorní 2 dni vopred, deň vopred aj v deň úlohy (o 8:00)."
                                } else {
                                    "Upozorní deň vopred aj v deň úlohy (o 8:00)."
                                }
                                Text(
                                    infoText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                val parsedCheck = parseSafeDate(reminderDate)
                                if (parsedCheck != null && parsedCheck.isBefore(LocalDate.now())) {
                                    Text(
                                        "Zvolený dátum už bol v minulosti.",
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Poznámka sa uloží po stlačení šípky späť (čas vzniku ostáva zachovaný).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        if (deleteTarget != null) {
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text("Vymazať poznámku?") },
                text = { Text("Táto poznámka sa odstráni z telefónu.") },
                confirmButton = {
                    TextButton(onClick = {
                        val target = deleteTarget!!
                        if (!target.audioPath.isNullOrBlank()) {
                            try { File(target.audioPath).delete() } catch (_: Exception) {}
                        }
                        Reminder.cancel(context, target.id)
                        store.recordDeletion(target.id)
                        notes = notes.filterNot { it.id == target.id }
                        store.save(notes)
                        deleteTarget = null
                    }) { Text("Vymazať") }
                },
                dismissButton = {
                    TextButton(onClick = { deleteTarget = null }) { Text("Zrušiť") }
                }
            )
        }
    }
}

private fun applyVoiceTranscriptToDraft(currentDraft: String, spokenText: String): String {
    val cleanSpoken = spokenText.trim()
    if (cleanSpoken.isEmpty()) return currentDraft

    val words = cleanSpoken.split(Regex("\\s+")).filter { it.isNotBlank() }
    val titlePart = words.take(6).joinToString(" ").replaceFirstChar { ch ->
        if (ch.isLowerCase()) ch.titlecase() else ch.toString()
    }
    val restPart = words.drop(6).joinToString(" ").trim()

    val formattedVoiceBlock = if (restPart.isNotEmpty()) {
        "$titlePart\n$titlePart $restPart"
    } else {
        titlePart
    }

    return if (currentDraft.isBlank()) {
        formattedVoiceBlock
    } else {
        currentDraft.trimEnd() + "\n" + formattedVoiceBlock
    }
}

private fun writeNoteToCalendar(context: Context, note: Note, isoDate: String) {
    try {
        val dueDate = parseSafeDate(isoDate) ?: return
        val zone = ZoneId.systemDefault()
        val startMillis = LocalDateTime.of(dueDate, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        val endMillis = startMillis + 30L * 60L * 1000L

        val calendarId = findWritableCalendarId(context)
        if (calendarId == null) {
            Toast.makeText(context, "V telefóne sa nenašiel žiadny kalendár na zápis.", Toast.LENGTH_SHORT).show()
            return
        }

        val eventValues = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, note.firstLineText())
            put(CalendarContract.Events.DESCRIPTION, note.text)
            put(CalendarContract.Events.DTSTART, startMillis)
            put(CalendarContract.Events.DTEND, endMillis)
            put(CalendarContract.Events.EVENT_TIMEZONE, zone.id)
        }

        val eventUri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, eventValues)
        val eventId = eventUri?.lastPathSegment?.toLongOrNull()
        if (eventId != null) {
            val reminderMinutes = buildList {
                add(0)
                add(24 * 60)
                if (note.reminderTwoDaysBefore) {
                    add(2 * 24 * 60)
                }
            }
            reminderMinutes.forEach { minutesBefore ->
                val reminderValues = ContentValues().apply {
                    put(CalendarContract.Reminders.EVENT_ID, eventId)
                    put(CalendarContract.Reminders.MINUTES, minutesBefore)
                    put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                }
                context.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, reminderValues)
            }
            Toast.makeText(context, "Udalosť uložená do kalendára s upozorneniami.", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "Nepodarilo sa vytvoriť udalosť v kalendári.", Toast.LENGTH_SHORT).show()
        }
    } catch (_: Exception) {
        Toast.makeText(context, "Chyba pri zápise do kalendára.", Toast.LENGTH_SHORT).show()
    }
}

private fun findWritableCalendarId(context: Context): Long? {
    val projection = arrayOf(
        CalendarContract.Calendars._ID,
        CalendarContract.Calendars.IS_PRIMARY,
        CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL
    )
    context.contentResolver.query(
        CalendarContract.Calendars.CONTENT_URI,
        projection,
        "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
        arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
        "${CalendarContract.Calendars.IS_PRIMARY} DESC"
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            return cursor.getLong(0)
        }
    }
    return null
}

private fun Note.firstLineText(): String {
    val firstNonEmptyLine = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
    return firstNonEmptyLine ?: title.ifBlank { "Bez názvu" }
}

private fun Note.secondaryMetaText(): String {
    val saved = formatSavedDateTime(savedAt)
    val parts = mutableListOf("Uložené: $saved")
    if (reminderEnabled && reminderDate != null) {
        val prefix = if (reminderTwoDaysBefore) "2d, 1d vopred a v deň" else "1d vopred a v deň"
        parts.add("Upozornenie: ${formatDate(reminderDate!!)} ($prefix 8:00)")
    }
    if (!audioPath.isNullOrBlank()) {
        parts.add("🎵 Zvukový záznam")
    }
    return parts.joinToString(" • ")
}

private fun formatSavedDateTime(millis: Long): String {
    val formatter = DateTimeFormatter.ofPattern("d. M. yyyy HH:mm")
    return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(formatter)
}

private fun parseSafeDate(value: String?): LocalDate? {
    if (value.isNullOrBlank()) return null
    return try {
        LocalDate.parse(value.trim())
    } catch (_: Exception) {
        try {
            val parts = value.trim().split("-")
            if (parts.size == 3) {
                LocalDate.of(parts[0].toInt(), parts[1].toInt(), parts[2].toInt())
            } else null
        } catch (_: Exception) {
            null
        }
    }
}

private fun formatDate(value: String): String =
    parseSafeDate(value)?.format(DateTimeFormatter.ofPattern("d. M. yyyy")) ?: value
