package com.example.logger

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.logger.ui.theme.LoggerTheme
import kotlinx.coroutines.delay
import java.io.File

private val LABELS = listOf("pocket", "table", "hand_active", "hand_idle")
private val TABS = listOf("Logger", "Live context", "Chat")

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LoggerTheme {
                var tab by rememberSaveable { mutableIntStateOf(0) }
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    Column(Modifier.padding(innerPadding)) {
                        PrimaryTabRow(selectedTabIndex = tab) {
                            TABS.forEachIndexed { i, title ->
                                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title) })
                            }
                        }
                        val content = Modifier.fillMaxSize().padding(16.dp)
                        when (tab) {
                            0 -> LoggerScreen(content)
                            1 -> LiveContextScreen(content)
                            else -> ChatScreen(content)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LoggerScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val status by SensorLoggingService.status.collectAsState()
    var label by rememberSaveable { mutableStateOf(LABELS[0]) }
    var participantId by rememberSaveable { mutableStateOf("") }
    var samples by remember { mutableLongStateOf(SensorLoggingService.samplesWritten.get()) }
    var elapsedMs by remember { mutableLongStateOf(0L) }
    var files by remember { mutableStateOf(listRecordings(context)) }
    val unavailable = remember {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        SensorLoggingService.SENSORS.filterKeys { sm.getDefaultSensor(it) == null }.values.toList()
    }

    // Refresh the file list whenever recording starts/stops, and poll the sample counter while active.
    LaunchedEffect(status.recording) {
        files = listRecordings(context)
        do {
            samples = SensorLoggingService.samplesWritten.get()
            elapsedMs = SystemClock.elapsedRealtime() - status.sessionStartElapsedMs
            delay(250)
        } while (status.recording)
    }

    val start = { SensorLoggingService.start(context, participantId, label) }
    // Notification permission only affects visibility of the notification; record either way.
    val notificationPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { start() }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = participantId,
            // Underscore is the filename field separator, so only allow letters, digits and '-'.
            onValueChange = { participantId = it.filter { c -> c.isLetterOrDigit() || c == '-' } },
            label = { Text("Participant ID") },
            singleLine = true,
            enabled = !status.recording,
            modifier = Modifier.fillMaxWidth(),
        )

        Column(Modifier.selectableGroup()) {
            Text("Label", style = MaterialTheme.typography.titleSmall)
            LABELS.forEach { option ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = label == option,
                            enabled = !status.recording,
                            role = Role.RadioButton,
                            onClick = { label = option },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = label == option, onClick = null, enabled = !status.recording)
                    Text(option, Modifier.padding(start = 8.dp))
                }
            }
        }

        Button(
            onClick = {
                when {
                    status.recording -> SensorLoggingService.stop(context)
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED ->
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else -> start()
                }
            },
            enabled = status.recording || participantId.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            val sessionS = SensorLoggingService.SESSION_MS / 1000
            Text(if (status.recording) "Stop early" else "Start %d:%02d session".format(sessionS / 60, sessionS % 60))
        }

        Text(
            when {
                status.recording -> sessionPhase(elapsedMs) +
                    "\n%,d rows written\n%s".format(samples, status.fileName)
                status.fileName == null -> "Idle"
                status.completed -> "Done: %d samples, %,d rows\n%s"
                    .format(SensorLoggingService.SAMPLE_COUNT, samples, status.fileName)
                else -> "Stopped early, saved as incomplete:\n${status.fileName}"
            },
            style = if (status.recording) MaterialTheme.typography.titleMedium else LocalTextStyle.current,
        )
        if (unavailable.isNotEmpty()) {
            Text(
                "Unavailable sensors: ${unavailable.joinToString()}",
                color = MaterialTheme.colorScheme.error,
            )
        }
        status.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Recordings (${files.size})", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = { shareFiles(context, files) },
                enabled = !status.recording && files.isNotEmpty(),
            ) { Text("Share all") }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(files, key = { it.name }) { file ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(file.name, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "%,d KB".format(file.length() / 1024),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    TextButton(
                        onClick = { shareFiles(context, listOf(file)) },
                        enabled = !status.recording,
                    ) { Text("Share") }
                }
            }
        }
    }
}

/** Countdown text for the timed session: 5 s warm-up, SAMPLE_COUNT x 15 s samples, 5 s discarded. */
private fun sessionPhase(elapsedMs: Long): String {
    val warmupMs = SensorLoggingService.WARMUP_NS / 1_000_000
    val sampleMs = SensorLoggingService.SAMPLE_NS / 1_000_000
    val recordEndMs = SensorLoggingService.RECORD_END_NS / 1_000_000
    fun secondsLeft(untilMs: Long) = ((untilMs - elapsedMs + 999) / 1000).coerceAtLeast(0)
    return when {
        elapsedMs < warmupMs -> "Get in position: recording starts in ${secondsLeft(warmupMs)} s"
        elapsedMs < recordEndMs -> {
            val left = secondsLeft(recordEndMs)
            "RECORDING sample %d/%d, %d:%02d left".format(
                (elapsedMs - warmupMs) / sampleMs + 1, SensorLoggingService.SAMPLE_COUNT, left / 60, left % 60
            )
        }
        else -> "Finished recording, stopping in ${secondsLeft(SensorLoggingService.SESSION_MS)} s"
    }
}

private fun listRecordings(context: Context): List<File> =
    context.getExternalFilesDir(null)
        ?.listFiles { f -> f.isFile && f.extension == "csv" }
        ?.sortedByDescending { it.lastModified() }
        ?: emptyList()

private fun shareFiles(context: Context, files: List<File>) {
    val uris = ArrayList<Uri>(files.map {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
    })
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    }
    intent.type = "text/csv"
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(intent, "Export recordings"))
}
