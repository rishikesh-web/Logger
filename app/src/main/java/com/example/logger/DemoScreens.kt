package com.example.logger

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun hasNotificationPermission(context: Context) =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

private fun formatTime(ms: Long, pattern: String = "HH:mm:ss") =
    SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ms))

// ---------------------------------------------------------------------------------------------
// Live context readout
// ---------------------------------------------------------------------------------------------

@Composable
fun LiveContextScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by DemoService.state.collectAsState()
    var dndGranted by remember { mutableStateOf(true) }
    // Re-checked periodically so the banner disappears after returning from Settings.
    LaunchedEffect(Unit) {
        val nm = context.getSystemService(NotificationManager::class.java)
        while (true) {
            dndGranted = nm.isNotificationPolicyAccessGranted
            delay(1000)
        }
    }
    // Notification permission only affects visibility of the notification; run either way.
    val notificationPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            DemoService.start(context)
        }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(
            onClick = {
                when {
                    state.running -> DemoService.stop(context)
                    !hasNotificationPermission(context) ->
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else -> DemoService.start(context)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (state.running) "Stop demo" else "Start demo")
        }

        if (!dndGranted) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Do Not Disturb access not granted: ringer changes are shown but not applied.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                }) { Text("Grant") }
            }
        }

        val current = state.current
        Text(
            text = when {
                !state.running -> "stopped"
                current == null -> "collecting…"
                else -> current.label.id
            },
            fontSize = 56.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            lineHeight = 60.sp,
            modifier = Modifier.fillMaxWidth(),
        )

        val ringer = state.ringer
        Text(
            text = when {
                !state.running || ringer == null -> "Ringer: —"
                ringer.applied -> "Ringer: ${DemoService.ringerModeName(ringer.mode)}"
                else -> "Would set: ${DemoService.ringerModeName(ringer.mode)}\n(${ringer.note})"
            },
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        FeatureStrip(current?.features, state.proximityMaxRange)
        if (state.missingSensors.isNotEmpty()) {
            Text(
                "Unavailable sensors: ${state.missingSensors.joinToString()}",
                color = MaterialTheme.colorScheme.error,
            )
        }

        HorizontalDivider()
        Text("Last ${DemoService.HISTORY_SIZE} classifications", style = MaterialTheme.typography.titleSmall)
        LazyColumn(Modifier.weight(1f)) {
            items(state.history) { c ->
                Row(Modifier.padding(vertical = 2.dp)) {
                    Text(formatTime(c.wallTimeMs), Modifier.width(88.dp))
                    Text(c.label.id, Modifier.weight(1f), fontWeight = FontWeight.Medium)
                    Text(DemoService.ringerModeFor(c.label)?.let(DemoService::ringerModeName) ?: "—")
                }
            }
        }
    }
}

@Composable
private fun FeatureStrip(f: FeatureVector?, proximityMaxRange: Float) {
    fun fmt(v: Double?, digits: Int) = if (v == null || v.isNaN()) "—" else "%.${digits}f".format(v)
    val proximity = when (f?.proximityNear) {
        1.0 -> "near"
        0.0 -> "far"
        else -> "—"
    }
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            FeatureCell("acc mean", fmt(f?.accelMagMean, 2))
            FeatureCell("acc std", fmt(f?.accelMagStd, 3))
            FeatureCell("gyro std", fmt(f?.gyroMagStd, 3))
            FeatureCell("light lux", fmt(f?.lightLux, 0))
            FeatureCell("prox", proximity)
        }
        if (!proximityMaxRange.isNaN()) {
            Text(
                "Proximity max range: $proximityMaxRange cm",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun FeatureCell(name: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium)
        Text(name, style = MaterialTheme.typography.labelSmall)
    }
}

// ---------------------------------------------------------------------------------------------
// Simulated chat
// ---------------------------------------------------------------------------------------------

data class ChatMessage(val id: Long, val text: String, val incoming: Boolean, val timeMs: Long)

/** Process-wide chat state so pending messages survive leaving the chat screen. Main thread only. */
object DemoChat {
    const val CONTACT = "Sam"
    const val DEFAULT_DELAY_SECONDS = 5
    private const val CHANNEL_ID = "chat"
    private const val NOTIFICATION_ID_BASE = 1000

    private val incomingTexts = listOf(
        "Hey, are you still at the lab?",
        "Did you see the email about Friday?",
        "Running 10 min late, sorry!",
        "Can you send me the slides when you get a chance?",
        "Lunch later? 🍜",
    )
    private var nextId = 0L
    private var incomingCount = 0
    private val scope = MainScope()

    private val _messages = MutableStateFlow(seedMessages())
    val messages: StateFlow<List<ChatMessage>> get() = _messages

    private val _pending = MutableStateFlow(0)
    val pending: StateFlow<Int> get() = _pending

    private fun message(text: String, incoming: Boolean, timeMs: Long) =
        ChatMessage(nextId++, text, incoming, timeMs)

    private fun seedMessages(): List<ChatMessage> {
        val now = System.currentTimeMillis()
        val min = 60_000L
        return listOf(
            message("Hey! Are you coming to the study session tomorrow?", true, now - 42 * min),
            message("Yes, should be there around 10", false, now - 40 * min),
            message("Great. Could you bring the consent forms?", true, now - 39 * min),
            message("Sure, I printed them this morning", false, now - 35 * min),
            message("Perfect, thanks 🙏", true, now - 34 * min),
        )
    }

    /** After [delaySeconds], posts a real notification and appends the message to the thread. */
    fun simulateIncoming(context: Context, delaySeconds: Int) {
        val app = context.applicationContext
        _pending.update { it + 1 }
        scope.launch {
            delay(delaySeconds * 1000L)
            val msg = message(incomingTexts[incomingCount++ % incomingTexts.size], true, System.currentTimeMillis())
            postNotification(app, msg)
            _messages.update { it + msg }
            _pending.update { it - 1 }
        }
    }

    private fun postNotification(context: Context, msg: ChatMessage) {
        if (!hasNotificationPermission(context)) return
        val nm = context.getSystemService(NotificationManager::class.java)
        // High importance with default sound and vibration, so the ringer mode alone decides how it
        // announces: ring in Normal, vibrate in Vibrate, nothing audible in Silent.
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Messages", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
            }
        )
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle(CONTACT)
            .setContentText(msg.text)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setWhen(msg.timeMs)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        nm.notify(NOTIFICATION_ID_BASE + msg.id.toInt(), notification)
    }
}

@Composable
fun ChatScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val messages by DemoChat.messages.collectAsState()
    val pending by DemoChat.pending.collectAsState()
    val demo by DemoService.state.collectAsState()
    var delayText by rememberSaveable { mutableStateOf(DemoChat.DEFAULT_DELAY_SECONDS.toString()) }
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }

    val simulate = {
        DemoChat.simulateIncoming(context, delayText.toIntOrNull() ?: DemoChat.DEFAULT_DELAY_SECONDS)
    }
    // Schedule even if denied; the message still appears in the thread.
    val notificationPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { simulate() }

    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text(DemoChat.CONTACT.take(1), color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Column(Modifier.padding(start = 12.dp)) {
                Text(DemoChat.CONTACT, style = MaterialTheme.typography.titleMedium)
                val ringer = demo.ringer
                Text(
                    text = when {
                        !demo.running -> "Context demo not running"
                        demo.current == null || ringer == null -> "Detecting context…"
                        else -> "${demo.current?.label?.id} · " +
                            (if (ringer.applied) "" else "would be ") +
                            DemoService.ringerModeName(ringer.mode)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        LazyColumn(
            Modifier.weight(1f),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(messages, key = { it.id }) { MessageBubble(it) }
        }

        if (pending > 0) {
            Text(
                if (pending == 1) "1 message on the way…" else "$pending messages on the way…",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        Row(
            Modifier.padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = delayText,
                onValueChange = { delayText = it.filter(Char::isDigit).take(3) },
                label = { Text("Delay (s)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(110.dp),
            )
            Button(
                onClick = {
                    if (hasNotificationPermission(context)) simulate()
                    else notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                },
                modifier = Modifier.weight(1f),
            ) {
                Text("Simulate incoming message")
            }
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val background =
        if (message.incoming) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.primary
    val foreground =
        if (message.incoming) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimary
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (message.incoming) Arrangement.Start else Arrangement.End,
    ) {
        Column(
            Modifier
                .widthIn(max = 280.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(background)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Text(message.text, color = foreground)
            Text(
                formatTime(message.timeMs, "HH:mm"),
                style = MaterialTheme.typography.labelSmall,
                color = foreground.copy(alpha = 0.7f),
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}
