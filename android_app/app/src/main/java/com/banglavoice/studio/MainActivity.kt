package com.banglavoice.studio

import android.Manifest
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

val Red = Color(0xFFE50914)
val Ink = Color(0xFF0D0D0D)
val Panel = Color(0xFF1A1A1A)
val Muted = Color(0xFFB3B3B3)
val Good = Color(0xFF4CAF50)
val Warn = Color(0xFFFFB300)
val Bad = Color(0xFFFF5252)

// ------------------------------------------------------------------------------------------
// Helpers
// ------------------------------------------------------------------------------------------

fun displayName(ctx: Context, uri: Uri): String {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) return c.getString(0) ?: "file"
    }
    return uri.lastPathSegment ?: "file"
}

suspend fun copyToCache(ctx: Context, uri: Uri, name: String): File = withContext(Dispatchers.IO) {
    val f = File(ctx.cacheDir, name)
    val input = ctx.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open the selected file")
    input.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
    f
}

fun durationSec(f: File): Double {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(f.absolutePath)
        (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0
    } catch (e: Exception) {
        0.0
    } finally {
        r.release()
    }
}

fun saveToDownloads(ctx: Context, src: File, name: String, mime: String): String {
    if (Build.VERSION.SDK_INT >= 29) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BanglaVoiceStudio")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Cannot create download entry")
        val out = ctx.contentResolver.openOutputStream(uri) ?: throw IOException("Cannot write download")
        out.use { o -> src.inputStream().use { it.copyTo(o) } }
    } else {
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "BanglaVoiceStudio")
        dir.mkdirs()
        src.copyTo(File(dir, name), overwrite = true)
    }
    return "Saved to Downloads/BanglaVoiceStudio/$name"
}

fun fmtTime(t: Double): String {
    val s = t.toInt()
    return "%d:%02d".format(s / 60, s % 60)
}

class Recorder(private val ctx: Context) {
    private var mr: MediaRecorder? = null
    private var file: File? = null

    fun start(target: File) {
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(128000)
            r.setOutputFile(target.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release()
            throw e
        }
        mr = r
        file = target
    }

    fun stop(): File? {
        val r = mr ?: return null
        mr = null
        return try {
            r.stop()
            file
        } catch (e: RuntimeException) {
            file?.delete()
            null
        } finally {
            r.release()
        }
    }
}

class Player {
    private var mp: MediaPlayer? = null

    fun play(src: String, onDone: () -> Unit, onError: (String) -> Unit) {
        stop()
        try {
            val p = MediaPlayer()
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_MEDIA).build()
            )
            p.setDataSource(src)
            p.setOnPreparedListener { it.start() }
            p.setOnCompletionListener { onDone() }
            p.setOnErrorListener { _, _, _ -> onError("Playback failed"); true }
            mp = p
            p.prepareAsync()
        } catch (e: Exception) {
            onError("Playback failed: ${e.message}")
        }
    }

    fun stop() {
        val p = mp
        mp = null
        if (p != null) {
            try { p.stop() } catch (e: Exception) { }
            p.release()
        }
    }
}

// ------------------------------------------------------------------------------------------
// ViewModel
// ------------------------------------------------------------------------------------------

class MainVm(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("bvs", Context.MODE_PRIVATE)
    val recorder = Recorder(app)
    val player = Player()

    var serverUrl by mutableStateOf(prefs.getString("url", "") ?: "")
    var status by mutableStateOf("Not connected")
    var voices by mutableStateOf<List<VoiceProfile>>(emptyList())
    var selectedVoice by mutableStateOf<VoiceProfile?>(null)
    var busy by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var progressMsg by mutableStateOf("")
    var toast by mutableStateOf<String?>(null)
    var playingKey by mutableStateOf<String?>(null)

    // Voice vault
    var voiceName by mutableStateOf("")
    var denoise by mutableStateOf(true)
    var uploadFile by mutableStateOf<File?>(null)
    var uploadName by mutableStateOf("")
    var uploadSecs by mutableDoubleStateOf(0.0)
    val clips = mutableStateMapOf<Int, File>()
    val clipSecs = mutableStateMapOf<Int, Double>()
    var recording by mutableStateOf(false)
    var recIdx by mutableIntStateOf(-1)
    var recStart by mutableLongStateOf(0L)

    // TTS
    var ttsText by mutableStateOf("")
    var speed by mutableFloatStateOf(1f)
    var pitch by mutableFloatStateOf(1f)
    var ttsFile by mutableStateOf<File?>(null)

    // Dubbing
    var dubVideo by mutableStateOf<File?>(null)
    var dubVideoName by mutableStateOf("")
    var dubId by mutableStateOf<String?>(null)
    val segments = mutableStateListOf<DubSegment>()
    var voiceVol by mutableFloatStateOf(1f)
    var bgVol by mutableFloatStateOf(0.6f)
    var dubFile by mutableStateOf<File?>(null)

    private fun api() = ApiService(serverUrl)

    fun note(m: String) {
        toast = m
    }

    fun setUrl(u: String) {
        serverUrl = u
        prefs.edit().putString("url", u.trim()).apply()
    }

    private fun launchTask(block: suspend () -> Unit) {
        viewModelScope.launch {
            busy = true
            progress = 0f
            progressMsg = ""
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast = e.message ?: e.toString()
            } finally {
                busy = false
            }
        }
    }

    private val onProgress: (Float, String) -> Unit = { p, m ->
        progress = p
        progressMsg = m
    }

    fun connect() = launchTask {
        try {
            val a = api()
            status = a.health()
            voices = a.voices()
            val sel = selectedVoice
            if (sel == null || voices.none { it.id == sel.id }) selectedVoice = voices.firstOrNull()
        } catch (e: Exception) {
            status = "Not connected"
            throw e
        }
    }

    private suspend fun refreshVoices() {
        voices = api().voices()
        val sel = selectedVoice
        if (sel == null || voices.none { it.id == sel.id }) selectedVoice = voices.firstOrNull()
    }

    // ---- playback ----
    fun play(key: String, src: String) {
        if (playingKey == key) {
            player.stop()
            playingKey = null
            return
        }
        playingKey = key
        player.play(src, onDone = { playingKey = null }, onError = { playingKey = null; toast = it })
    }

    fun playVoice(v: VoiceProfile) {
        val a = api()
        if (a.base.isEmpty()) {
            note("Paste the server URL first")
            return
        }
        play("v:${v.id}", a.voiceAudioUrl(v.id))
    }

    // ---- vault ----
    fun pickAudio(uri: Uri) {
        launchTask {
            val name = displayName(app, uri)
            val f = copyToCache(app, uri, "upload_" + name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            val s = withContext(Dispatchers.IO) { durationSec(f) }
            if (s <= 0.0) {
                f.delete()
                throw IOException("Could not read the audio duration - use an MP3 or WAV file")
            }
            uploadFile = f
            uploadName = name
            uploadSecs = s
            if (voiceName.isBlank()) voiceName = name.substringBeforeLast('.')
            if (s < MIN_SECONDS) note("Needs at least 30s (this file is ${s.toInt()}s). Add more audio or record the prompts.")
        }
    }

    fun clearUpload() {
        uploadFile = null
        uploadName = ""
        uploadSecs = 0.0
    }

    fun toggleRecord(idx: Int) {
        if (recording) {
            val f = recorder.stop()
            val i = recIdx
            recording = false
            recIdx = -1
            val s = if (f != null) durationSec(f) else 0.0
            if (f != null && s >= 1.0) {
                clips[i] = f
                clipSecs[i] = s
            } else {
                note("Recording too short - try again")
            }
        } else {
            player.stop()
            playingKey = null
            try {
                recorder.start(File(app.cacheDir, "clip_$idx.m4a"))
                recording = true
                recIdx = idx
                recStart = SystemClock.elapsedRealtime()
            } catch (e: Exception) {
                note("Microphone error: ${e.message}")
            }
        }
    }

    fun saveVoice() {
        val files = buildList {
            uploadFile?.let { add(it) }
            for (i in 0..4) clips[i]?.let { add(it) }
        }
        if (files.isEmpty()) {
            note("Add an upload or record at least one prompt")
            return
        }
        launchTask {
            progressMsg = "Uploading and processing voice..."
            val v = api().addVoice(voiceName.trim(), files, denoise)
            refreshVoices()
            selectedVoice = voices.firstOrNull { it.id == v.id } ?: selectedVoice
            clearUpload()
            clips.clear()
            clipSecs.clear()
            voiceName = ""
            note("Voice saved: ${v.name} (${v.accuracy}% accuracy)")
        }
    }

    fun deleteVoice(id: String) {
        launchTask {
            if (playingKey == "v:$id") {
                player.stop()
                playingKey = null
            }
            api().deleteVoice(id)
            refreshVoices()
        }
    }

    // ---- TTS ----
    fun insertTag(tag: String) {
        val t = ttsText
        ttsText = if (t.isEmpty() || t.endsWith(" ") || t.endsWith("\n")) "$t$tag " else "$t $tag "
    }

    fun generateTts() {
        val v = selectedVoice
        if (v == null) {
            note("Select a voice first")
            return
        }
        if (ttsText.isBlank()) {
            note("Type some Bengali or Banglish text first")
            return
        }
        launchTask {
            player.stop()
            playingKey = null
            val out = File(app.cacheDir, "tts_${System.currentTimeMillis()}.mp3")
            ttsFile = api().tts(v.id, ttsText, speed, pitch, onProgress, out)
            note("Voice ready - tap Play or Download")
        }
    }

    // ---- dubbing ----
    fun pickVideo(uri: Uri) {
        launchTask {
            val f = copyToCache(app, uri, "dub_input.mp4")
            dubVideo = f
            dubVideoName = displayName(app, uri)
            dubId = null
            dubFile = null
            segments.clear()
        }
    }

    fun analyze() {
        val f = dubVideo
        if (f == null) {
            note("Pick an English MP4 first")
            return
        }
        launchTask {
            val (id, segs) = api().analyzeVideo(f, onProgress)
            dubId = id
            dubFile = null
            segments.clear()
            segments.addAll(segs)
            if (segs.isEmpty()) note("No speech detected in this video")
        }
    }

    fun renderDub() {
        val id = dubId
        val v = selectedVoice
        if (id == null) {
            note("Transcribe and translate a video first")
            return
        }
        if (v == null) {
            note("Select a voice first")
            return
        }
        launchTask {
            val out = File(app.cacheDir, "dub_${System.currentTimeMillis()}.mp4")
            dubFile = api().renderDub(id, segments.toList(), v.id, voiceVol, bgVol, onProgress, out)
            note("Dubbed video ready - tap Download")
        }
    }

    fun download(f: File, name: String, mime: String) {
        launchTask {
            note(withContext(Dispatchers.IO) { saveToDownloads(app, f, name, mime) })
        }
    }

    override fun onCleared() {
        if (recording) recorder.stop()
        player.stop()
    }
}

// ------------------------------------------------------------------------------------------
// UI
// ------------------------------------------------------------------------------------------

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AppTheme { App() } }
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Red, onPrimary = Color.White, secondary = Red,
            background = Ink, onBackground = Color.White,
            surface = Panel, onSurface = Color.White,
            surfaceVariant = Color(0xFF262626), onSurfaceVariant = Muted,
            error = Bad
        ),
        content = content
    )
}

@Composable
fun SectionTitle(t: String) {
    Text(t, color = Red, fontWeight = FontWeight.Bold, fontSize = 15.sp)
}

@Composable
fun TabColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content
    )
}

@Composable
fun TagChip(label: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.clip(shape).border(1.dp, Red, shape).background(Panel)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp)
    ) { Text(label, color = Color.White, fontSize = 13.sp) }
}

@Composable
fun AccuracyMeter(sec: Double) {
    val pct = accuracyOf(sec)
    val (label, col) = when {
        sec < MIN_SECONDS -> "Too short - need ${(MIN_SECONDS - sec).toInt() + 1}s more" to Bad
        pct < 70 -> "Fair - more audio gives a closer clone" to Warn
        pct < 90 -> "Good" to Good
        else -> "Excellent" to Good
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Accuracy Meter", fontWeight = FontWeight.Bold)
            Text("$pct% - ${sec.toInt()}s", color = col, fontWeight = FontWeight.Bold)
        }
        LinearProgressIndicator(
            progress = { pct / 100f }, color = col, trackColor = Color(0xFF333333),
            modifier = Modifier.fillMaxWidth().height(8.dp)
        )
        Text(label, color = col, fontSize = 12.sp)
    }
}

@Composable
fun VoiceSelector(vm: MainVm) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            val v = vm.selectedVoice
            Text(
                if (v == null) "Select voice  ▾" else "${v.name} - ${v.accuracy}%  ▾",
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (vm.voices.isEmpty()) {
                DropdownMenuItem(text = { Text("No voices - add one in Voice Vault") }, onClick = { open = false })
            }
            vm.voices.forEach { v ->
                DropdownMenuItem(
                    text = { Text("${v.name} - ${v.accuracy}%") },
                    onClick = { vm.selectedVoice = v; open = false }
                )
            }
        }
    }
}

@Composable
fun Header(vm: MainVm) {
    Column(Modifier.fillMaxWidth().background(Panel).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("BANGLA VOICE STUDIO", color = Red, fontWeight = FontWeight.Black, fontSize = 16.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = vm.serverUrl,
                onValueChange = { vm.setUrl(it) },
                label = { Text("Server URL (Colab / Cloudflare Tunnel)") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { vm.connect() }, enabled = !vm.busy) { Text("Connect") }
        }
        Text(vm.status, color = if (vm.status.startsWith("Connected")) Good else Muted, fontSize = 12.sp)
    }
}

@Composable
fun App(vm: MainVm = viewModel()) {
    val ctx = LocalContext.current
    val snack = remember { SnackbarHostState() }
    var tab by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf<Triple<File, String, String>?>(null) }

    LaunchedEffect(vm.toast) {
        val m = vm.toast
        if (m != null) {
            snack.showSnackbar(m)
            vm.toast = null
        }
    }

    val storagePerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val p = pending
        pending = null
        if (ok && p != null) vm.download(p.first, p.second, p.third) else vm.note("Storage permission denied")
    }

    val download: (File, String, String) -> Unit = { f, n, m ->
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pending = Triple(f, n, m)
            storagePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            vm.download(f, n, m)
        }
    }

    Scaffold(containerColor = Ink, snackbarHost = { SnackbarHost(snack) }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Header(vm)
            if (vm.busy) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    if (vm.progress > 0f) {
                        LinearProgressIndicator(progress = { vm.progress }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (vm.progressMsg.isNotBlank()) Text(vm.progressMsg, color = Muted, fontSize = 12.sp)
                }
            }
            TabRow(selectedTabIndex = tab, containerColor = Ink, contentColor = Red) {
                listOf("Voice Vault", "Bengali TTS", "Video Dub").forEachIndexed { i, t ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, maxLines = 1) })
                }
            }
            when (tab) {
                0 -> VaultTab(vm)
                1 -> TtsTab(vm, download)
                else -> DubTab(vm, download)
            }
        }
    }
}

@Composable
fun VaultTab(vm: MainVm) {
    val ctx = LocalContext.current
    val pickAudio = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { u ->
        if (u != null) vm.pickAudio(u)
    }
    var pendingIdx by remember { mutableIntStateOf(0) }
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) vm.toggleRecord(pendingIdx) else vm.note("Microphone permission is required to record")
    }
    var elapsed by remember { mutableLongStateOf(0L) }
    LaunchedEffect(vm.recording) {
        while (vm.recording) {
            elapsed = (SystemClock.elapsedRealtime() - vm.recStart) / 1000
            delay(250)
        }
    }
    val total = vm.uploadSecs + vm.clipSecs.values.sum()
    val full = vm.voices.size >= MAX_VOICES

    TabColumn {
        SectionTitle("Add a voice")
        OutlinedTextField(
            value = vm.voiceName, onValueChange = { vm.voiceName = it },
            label = { Text("Voice name") }, singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = vm.denoise, onCheckedChange = { vm.denoise = it },
                colors = SwitchDefaults.colors(checkedTrackColor = Red)
            )
            Spacer(Modifier.width(10.dp))
            Text("Noise Cancellation ${if (vm.denoise) "ON" else "OFF"}", fontWeight = FontWeight.Bold)
        }
        OutlinedButton(
            onClick = { pickAudio.launch("audio/*") }, enabled = !vm.busy && !vm.recording,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Upload MP3 / WAV (min 30s)") }
        if (vm.uploadFile != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${vm.uploadName} - ${vm.uploadSecs.toInt()}s",
                    color = if (vm.uploadSecs >= MIN_SECONDS) Good else Warn,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { vm.clearUpload() }) { Text("Remove", color = Bad) }
            }
        }

        SectionTitle("Live recorder - 5 guided emotions")
        Text(
            "Read each line aloud with the emotion shown. Recordings and any uploaded file are combined into one voice.",
            color = Muted, fontSize = 12.sp
        )
        PROMPTS.forEachIndexed { i, p ->
            val isRec = vm.recording && vm.recIdx == i
            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(p.emotion, color = Red, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        val s = vm.clipSecs[i]
                        if (s != null) Text("${s.toInt()}s ✓", color = Good, fontWeight = FontWeight.Bold)
                    }
                    Text(p.hint, color = Muted, fontSize = 12.sp)
                    Text(p.text, fontSize = 15.sp)
                    Button(
                        onClick = {
                            if (isRec) {
                                vm.toggleRecord(i)
                            } else if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                vm.toggleRecord(i)
                            } else {
                                pendingIdx = i
                                micPerm.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        enabled = !vm.busy && (!vm.recording || isRec)
                    ) {
                        Text(
                            if (isRec) "■ Stop (${elapsed}s)"
                            else if (vm.clips.containsKey(i)) "● Re-record" else "● Record"
                        )
                    }
                }
            }
        }

        AccuracyMeter(total)
        Button(
            onClick = { vm.saveVoice() },
            enabled = !vm.busy && !vm.recording && !full && total >= MIN_SECONDS && vm.voiceName.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Save voice to vault") }
        if (full) Text("Vault is full ($MAX_VOICES/$MAX_VOICES). Delete a voice to add another.", color = Bad, fontSize = 12.sp)

        SectionTitle("Saved voices (${vm.voices.size}/$MAX_VOICES)")
        if (vm.voices.isEmpty()) Text("No voices yet. Connect to your server, then add one above.", color = Muted)
        vm.voices.forEach { v ->
            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                Row(Modifier.padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(v.name, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${v.duration.toInt()}s - accuracy ${v.accuracy}%", color = Muted, fontSize = 12.sp)
                    }
                    TextButton(onClick = { vm.playVoice(v) }) {
                        Text(if (vm.playingKey == "v:${v.id}") "■ Stop" else "▶ Play", color = Red)
                    }
                    TextButton(onClick = { vm.deleteVoice(v.id) }, enabled = !vm.busy) { Text("Delete", color = Bad) }
                }
            }
        }
    }
}

@Composable
fun TtsTab(vm: MainVm, download: (File, String, String) -> Unit) {
    TabColumn {
        SectionTitle("Voice")
        VoiceSelector(vm)
        OutlinedTextField(
            value = vm.ttsText, onValueChange = { vm.ttsText = it },
            label = { Text("Bengali / Banglish text") }, minLines = 5, modifier = Modifier.fillMaxWidth()
        )
        Text("Reaction chips (added at the end of the text)", color = Muted, fontSize = 12.sp)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            REACTION_TAGS.forEach { tag -> TagChip(tag) { vm.insertTag(tag) } }
        }
        Text("Speed: ${"%.2f".format(vm.speed)}x")
        Slider(
            value = vm.speed, onValueChange = { vm.speed = it }, valueRange = 0.5f..1.5f,
            colors = SliderDefaults.colors(thumbColor = Red, activeTrackColor = Red)
        )
        Text("Pitch: ${"%.2f".format(vm.pitch)}x")
        Slider(
            value = vm.pitch, onValueChange = { vm.pitch = it }, valueRange = 0.7f..1.3f,
            colors = SliderDefaults.colors(thumbColor = Red, activeTrackColor = Red)
        )
        Button(onClick = { vm.generateTts() }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
            Text("Generate Voice")
        }
        val f = vm.ttsFile
        if (f != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.play("tts", f.absolutePath) }, modifier = Modifier.weight(1f)) {
                    Text(if (vm.playingKey == "tts") "■ Stop" else "▶ Play")
                }
                Button(
                    onClick = { download(f, "bangla_voice_${System.currentTimeMillis()}.mp3", "audio/mpeg") },
                    enabled = !vm.busy, modifier = Modifier.weight(1f)
                ) { Text("Download MP3") }
            }
        }
    }
}

@Composable
fun DubTab(vm: MainVm, download: (File, String, String) -> Unit) {
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { u ->
        if (u != null) vm.pickVideo(u)
    }
    TabColumn {
        SectionTitle("1 - Voice")
        VoiceSelector(vm)
        SectionTitle("2 - English MP4")
        OutlinedButton(
            onClick = { pickVideo.launch("video/*") }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (vm.dubVideo == null) "Pick English MP4" else "Video: ${vm.dubVideoName}",
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        Button(
            onClick = { vm.analyze() }, enabled = !vm.busy && vm.dubVideo != null, modifier = Modifier.fillMaxWidth()
        ) { Text("Transcribe & Translate to Bengali") }

        if (vm.dubId != null) {
            SectionTitle("3 - Edit Bengali script")
            if (vm.segments.isEmpty()) Text("No speech was detected in this video.", color = Muted)
            vm.segments.forEachIndexed { i, s ->
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${fmtTime(s.start)} → ${fmtTime(s.end)}", color = Red, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(s.en, color = Muted, fontSize = 13.sp)
                        OutlinedTextField(
                            value = s.bn, onValueChange = { vm.segments[i] = s.copy(bn = it) },
                            label = { Text("Bengali") }, modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
            SectionTitle("4 - Mix & render")
            Text("Voice volume: ${(vm.voiceVol * 100).toInt()}%")
            Slider(
                value = vm.voiceVol, onValueChange = { vm.voiceVol = it }, valueRange = 0f..2f,
                colors = SliderDefaults.colors(thumbColor = Red, activeTrackColor = Red)
            )
            Text("Background SFX volume: ${(vm.bgVol * 100).toInt()}%")
            Slider(
                value = vm.bgVol, onValueChange = { vm.bgVol = it }, valueRange = 0f..2f,
                colors = SliderDefaults.colors(thumbColor = Red, activeTrackColor = Red)
            )
            Button(onClick = { vm.renderDub() }, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) {
                Text("Render Dubbed Video")
            }
        }
        val f = vm.dubFile
        if (f != null) {
            Button(
                onClick = { download(f, "dubbed_${System.currentTimeMillis()}.mp4", "video/mp4") },
                enabled = !vm.busy, modifier = Modifier.fillMaxWidth()
            ) { Text("Download Final Dubbed MP4") }
        }
    }
}
