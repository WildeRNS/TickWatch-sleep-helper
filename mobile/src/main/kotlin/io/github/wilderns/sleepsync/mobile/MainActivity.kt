package io.github.wilderns.sleepsync.mobile

import android.Manifest
import android.app.TimePickerDialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import io.github.wilderns.sleepsync.shared.LiveSleepState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Locale
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.wilderns.sleepsync.shared.ha.HomeAssistantClient
import io.github.wilderns.sleepsync.shared.ha.HomeAssistantSettings
import io.github.wilderns.sleepsync.shared.ha.HomeAssistantStore
import io.github.wilderns.sleepsync.mobile.data.BridgeUiPrefs
import io.github.wilderns.sleepsync.mobile.data.LiveStateRepository
import io.github.wilderns.sleepsync.mobile.ble.BleBridgeService
import io.github.wilderns.sleepsync.mobile.ha.HomeAssistantPublisher
import io.github.wilderns.sleepsync.mobile.ui.BridgeCard
import io.github.wilderns.sleepsync.mobile.ui.HomeAssistantCard
import io.github.wilderns.sleepsync.mobile.data.SettingsRepository
import io.github.wilderns.sleepsync.mobile.ble.BleBridgeClient
import io.github.wilderns.sleepsync.mobile.dnd.ChargerDnd
import io.github.wilderns.sleepsync.mobile.data.SleepRepository
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.shared.ble.QuietSync
import io.github.wilderns.sleepsync.shared.ble.ScheduleStamp
import io.github.wilderns.sleepsync.shared.SleepSchedule
import io.github.wilderns.sleepsync.shared.SleepSession
import io.github.wilderns.sleepsync.shared.SleepStage
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app is always light: white status/navigation icons on the pale background were
        // invisible (targetSdk 37 draws edge-to-edge with transparent bars).
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        setContent { MaterialTheme { MobileApp() } }
    }
}

private fun requiredPermissions(): List<String> = buildList {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(Manifest.permission.BLUETOOTH_SCAN)
        add(Manifest.permission.BLUETOOTH_CONNECT)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MobileApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sessionsRepository = SleepRepository.get(context)
    val settings = SettingsRepository.get(context)

    val sessions by sessionsRepository.sessions.collectAsStateWithLifecycle()
    val schedule by settings.schedule.collectAsStateWithLifecycle()
    val synced by settings.synced.collectAsStateWithLifecycle()
    val live by LiveStateRepository.get(context).state.collectAsStateWithLifecycle()
    val haSettings by HomeAssistantStore.get(context).settings.collectAsStateWithLifecycle()
    val bridgeLinked by BleBridgeClient.get(context).linked.collectAsStateWithLifecycle()
    val syncQuiet by QuietSync.enabled.collectAsStateWithLifecycle()
    val richNotification by BridgeUiPrefs.rich.collectAsStateWithLifecycle()
    val chargerDnd by ChargerDnd.settings.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        BridgeUiPrefs.load(context)
        ChargerDnd.load(context)
    }
    val publisher = remember { HomeAssistantPublisher.get(context) }
    LaunchedEffect(Unit) { publisher.start() }
    // The bridge is a scanning GATT central and posts an ongoing notification: on a fresh install
    // nothing else asks for these grants, and the card would just say the watch is not linked.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { BleBridgeService.start(context) }
    LaunchedEffect(Unit) {
        val missing = requiredPermissions()
            .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }
    // Foreground start is allowed here, which is why the bridge is (re)started from the UI as well.
    LaunchedEffect(Unit) { BleBridgeService.start(context) }

    // The phone has no Wear OS companion, so the Data Layer never delivers a night here. Home
    // Assistant is the shared record: read the last sleep back from it instead.
    var lastNight by remember { mutableStateOf<HomeAssistantClient.LastNight?>(null) }
    var lastNightLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(haSettings) {
        lastNightLoaded = false
        lastNight = if (haSettings.enabled && haSettings.configured) {
            HomeAssistantClient(haSettings).lastNight()
        } else {
            null
        }
        lastNightLoaded = true
    }

    // Deleting a night is irreversible, so both paths ask first.
    var confirmClear by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<SleepSession?>(null) }

    fun persist(updated: SleepSchedule) {
        settings.updateLocal(updated)
        // The bridge is the only transport: a phone without a Wear OS companion cannot reach the watch
        // any other way. The stamp lets the watch tell a fresh edit from a stale copy.
        val at = System.currentTimeMillis()
        ScheduleStamp.mark(context, at)
        BleBridgeClient.get(context).send(
            BridgeMessage.Schedule(schedule = updated, atUtcMs = at, origin = BridgeMessage.ORIGIN_PHONE),
        )
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                BridgeCard(
                    linked = bridgeLinked,
                    live = live,
                    syncQuiet = syncQuiet,
                    richNotification = richNotification,
                    onRichNotificationChange = { value -> BridgeUiPrefs.store(context, value) },
                    onSyncQuietChange = { value ->
                        QuietSync.store(context, value)
                        BleBridgeClient.get(context).send(
                            BridgeMessage.Settings(
                                syncQuiet = value,
                                atUtcMs = QuietSync.changedAt(),
                                origin = BridgeMessage.ORIGIN_PHONE,
                            ),
                        )
                    },
                )
            }
            item { LiveStateCard(live) }
            item { LastNightCard(haSettings, lastNight, lastNightLoaded) }
            item { HomeAssistantCard(haSettings) { HomeAssistantStore.get(context).save(it); publisher.republish() } }
            item {
                ScheduleCard(
                    schedule = schedule,
                    synced = synced,
                    onChange = ::persist,
                    chargerDnd = chargerDnd,
                    onChargerDndChange = { value -> ChargerDnd.update(context, value) },
                )
            }

            if (sessions.isEmpty()) {
                item { EmptyHint() }
            } else {
                item { ClearHistoryButton { confirmClear = true } }
                items(sessions, key = { it.sessionId }) { session ->
                    SessionCard(session, onDelete = { pendingDelete = session })
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.history_clear_title)) },
            text = { Text(stringResource(R.string.history_clear_body, sessions.size)) },
            confirmButton = {
                TextButton(onClick = {
                    sessionsRepository.clear()
                    confirmClear = false
                }) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    pendingDelete?.let { target ->
        val whenText = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(target.asleepStartUtcMs ?: target.startUtcMs))
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.history_delete_title)) },
            text = { Text(stringResource(R.string.history_delete_body, whenText)) },
            confirmButton = {
                TextButton(onClick = {
                    sessionsRepository.remove(target.sessionId)
                    pendingDelete = null
                }) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

/**
 * The last night as Home Assistant recorded it.
 *
 * This is the phone's only honest source of a finished night: without a Wear OS companion the Data
 * Layer has no node, so sessions never arrive here and the list below holds only what was imported
 * by hand. Hidden entirely when Home Assistant is not configured.
 */
@Composable
private fun LastNightCard(
    settings: HomeAssistantSettings,
    night: HomeAssistantClient.LastNight?,
    loaded: Boolean,
) {
    if (!settings.enabled || !settings.configured) return
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.last_night_title),
                style = MaterialTheme.typography.titleMedium,
            )
            when {
                !loaded -> Text(text = "…", style = MaterialTheme.typography.bodyMedium)
                night == null -> Text(
                    text = stringResource(R.string.last_night_none),
                    style = MaterialTheme.typography.bodyMedium,
                )
                else -> {
                    // The night is reported as a whole by the four sensors; the live boolean only
                    // says whether the wearer is asleep right now.
                    if (night.asleep) {
                        Text(
                            text = stringResource(
                                R.string.last_night_sleeping_now,
                                formatSince(night.since) ?: stringResource(R.string.last_night_unknown_time),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    val range = night.nightRange
                    val total = night.totalMinutes
                    if (range != null || total != null) {
                        if (range != null) {
                            Text(
                                text = stringResource(R.string.last_night_range, range),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        night.fellAsleep?.let {
                            Text(
                                text = stringResource(R.string.last_night_fell_asleep, it),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        night.wokeUp?.let {
                            Text(
                                text = stringResource(R.string.last_night_woke_up, it),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        if (total != null) {
                            Text(
                                text = stringResource(R.string.last_night_total, formatDuration(total * 60_000L)),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    } else if (!night.asleep) {
                        Text(
                            text = stringResource(R.string.last_night_none),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}

/** `since` comes as `2026-12-18 22:00:37` (helper) or ISO with an offset (state attribute). */
private fun formatSince(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val patterns = listOf("yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd HH:mm:ss")
    for (pattern in patterns) {
        val parsed = runCatching { SimpleDateFormat(pattern, Locale.US).parse(raw) }.getOrNull()
        if (parsed != null) return SimpleDateFormat("HH:mm", Locale.getDefault()).format(parsed)
    }
    return null
}

/**
 * What the watch is doing right now.
 *
 * Fed by [io.github.wilderns.sleepsync.shared.SLEEP_STATE_PATH] messages, which the watch sends the
 * moment detection changes — so the phone shows "sleeping since 21:14" during the night instead of
 * only after the session arrives.
 */
@Composable
private fun LiveStateCard(state: LiveSleepState?) {
    val asleep = state?.asleep == true
    val running = state?.sessionRunning == true
    val title = when {
        asleep -> stringResource(R.string.live_asleep)
        running -> stringResource(R.string.live_awake_tracking)
        else -> stringResource(R.string.live_idle)
    }
    val detail = when {
        asleep && state?.asleepSinceUtcMs != null ->
            stringResource(R.string.live_since, formatClock(state.asleepSinceUtcMs!!))
        running && state?.sessionStartedUtcMs != null ->
            stringResource(R.string.live_started, formatClock(state.sessionStartedUtcMs!!))
        else -> stringResource(R.string.live_no_session)
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = stringResource(R.string.live_title), style = MaterialTheme.typography.titleMedium)
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(text = detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun formatClock(utcMs: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(utcMs))

@Composable
private fun ScheduleCard(
    schedule: SleepSchedule,
    synced: Boolean,
    onChange: (SleepSchedule) -> Unit,
    chargerDnd: ChargerDnd.Settings,
    onChargerDndChange: (ChargerDnd.Settings) -> Unit,
) {
    val context = LocalContext.current

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.title_auto),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.label_schedule_enabled),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(
                    checked = schedule.enabled,
                    onCheckedChange = { onChange(schedule.copy(enabled = it)) },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { pickTime(context, schedule.startMinuteOfDay) { onChange(schedule.copy(startMinuteOfDay = it)) } },
                ) {
                    Text(stringResource(R.string.button_start, schedule.startLabel))
                }
                OutlinedButton(
                    onClick = { pickTime(context, schedule.endMinuteOfDay) { onChange(schedule.copy(endMinuteOfDay = it)) } },
                ) {
                    Text(stringResource(R.string.button_end, schedule.endLabel))
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.label_dnd),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(
                    checked = schedule.dndWhileSleeping,
                    onCheckedChange = { onChange(schedule.copy(dndWhileSleeping = it)) },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.label_silent_mode),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(
                    checked = schedule.silentModeEnabled,
                    onCheckedChange = { onChange(schedule.copy(silentModeEnabled = it)) },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        pickTime(context, schedule.silentStartMinuteOfDay) {
                            onChange(schedule.copy(silentStartMinuteOfDay = it))
                        }
                    },
                ) {
                    Text(stringResource(R.string.button_silent_start, schedule.silentStartLabel))
                }
                OutlinedButton(
                    onClick = {
                        pickTime(context, schedule.silentEndMinuteOfDay) {
                            onChange(schedule.copy(silentEndMinuteOfDay = it))
                        }
                    },
                ) {
                    Text(stringResource(R.string.button_silent_end, schedule.silentEndLabel))
                }
            }

            // Phone-only: the watch does nothing on the charger, this phone puts itself into DND.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.label_charger_dnd),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(
                    checked = chargerDnd.enabled,
                    onCheckedChange = { onChargerDndChange(chargerDnd.copy(enabled = it)) },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        pickTime(context, chargerDnd.startMinuteOfDay) {
                            onChargerDndChange(chargerDnd.copy(startMinuteOfDay = it))
                        }
                    },
                ) {
                    Text(stringResource(R.string.button_charger_start, chargerDnd.startLabel))
                }
                OutlinedButton(
                    onClick = {
                        pickTime(context, chargerDnd.endMinuteOfDay) {
                            onChargerDndChange(chargerDnd.copy(endMinuteOfDay = it))
                        }
                    },
                ) {
                    Text(stringResource(R.string.button_charger_end, chargerDnd.endLabel))
                }
            }

            Text(
                text = stringResource(
                    if (synced) R.string.status_synced else R.string.status_not_synced,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun EmptyHint() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.empty_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.empty_body), style = MaterialTheme.typography.bodyMedium)
    }
}

/** Sits directly above the history: the whole list can be dropped, with one confirmation. */
@Composable
private fun ClearHistoryButton(onClear: () -> Unit) {
    OutlinedButton(onClick = onClear, modifier = Modifier.fillMaxWidth()) {
        Icon(painter = painterResource(R.drawable.ic_delete), contentDescription = null)
        Text(
            text = stringResource(R.string.history_clear_all),
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
private fun SessionCard(session: SleepSession, onDelete: () -> Unit) {
    // The card is the night, so its header is the moment sleep actually began, not the earlier
    // moment the watch started recording (usually 22:00, or a false first block).
    val shownStartMs = session.asleepStartUtcMs ?: session.startUtcMs
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    modifier = Modifier.weight(1f),
                    text = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                        .format(Date(shownStartMs)),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                IconButton(onClick = onDelete) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = stringResource(R.string.cd_delete_record),
                    )
                }
            }
            Text(
                text = stringResource(R.string.session_in_bed, formatDuration(session.durationMs)),
                style = MaterialTheme.typography.bodyMedium,
            )
            // Sessions from older builds carry stages instead of a verdict: for them "no sleep
            // detected" would be wrong, so the sleep block is skipped and the stage bars are shown.
            if (!session.hasStages && session.asleepMs > 0) {
                Text(
                    text = stringResource(R.string.session_asleep, formatDuration(session.asleepMs)),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (session.wakeCount > 0) {
                    // The night is one session; the wake-ups inside it are reported, not split out.
                    Text(
                        text = stringResource(
                            R.string.session_wakes,
                            session.wakeCount,
                            formatDuration(session.awakeMs),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                session.asleepStartUtcMs?.let { from ->
                    session.asleepEndUtcMs?.let { to ->
                        Text(
                            text = stringResource(
                                R.string.session_asleep_range,
                                DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(from)),
                                DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(to)),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                // Steps confirmed the wearer was out of bed: the time the night was actually ended.
                session.gotUpUtcMs?.let { up ->
                    Text(
                        text = stringResource(
                            R.string.session_got_up,
                            DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(up)),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else if (!session.hasStages) {
                Text(
                    text = stringResource(R.string.session_no_sleep),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            session.avgHeartRate?.let {
                Text(
                    text = stringResource(R.string.session_avg_pulse, it),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (session.hasStages) {
                // Only sessions recorded by older builds carry stages; they are shown as-is.
                StageBar(session)
                Text(text = stageSummary(session), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Stage bar: each row's width is proportional to the time spent in that stage. */
@Composable
private fun StageBar(session: SleepSession) {
    val total = session.durationMs.coerceAtLeast(1)
    val stages = listOf(SleepStage.DEEP, SleepStage.LIGHT, SleepStage.REM, SleepStage.AWAKE)
    val time = session.timeInStageMs
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        stages.forEach { stage ->
            val part = (time[stage] ?: 0L).toFloat() / total
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stageLabel(stage),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(end = 8.dp),
                )
                LinearProgressIndicator(
                    progress = { part.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** System time picker dialog: stable API, no extra dependencies. */
private fun pickTime(context: Context, minuteOfDay: Int, onPick: (Int) -> Unit) {
    TimePickerDialog(
        context,
        { _, hour, minute -> onPick(hour * 60 + minute) },
        minuteOfDay / 60,
        minuteOfDay % 60,
        true,
    ).show()
}

@Composable
private fun stageLabel(stage: SleepStage): String = stringResource(
    when (stage) {
        SleepStage.AWAKE -> R.string.stage_awake
        SleepStage.LIGHT -> R.string.stage_light
        SleepStage.DEEP -> R.string.stage_deep
        SleepStage.REM -> R.string.stage_rem
    },
)

@Composable
private fun stageSummary(session: SleepSession): String {
    val entries = session.timeInStageMs.entries.sortedByDescending { it.value }
    val parts = ArrayList<String>(entries.size)
    for ((stage, ms) in entries) {
        parts += "${stageLabel(stage)} ${formatDuration(ms)}"
    }
    return parts.joinToString(" · ")
}

@Composable
private fun formatDuration(ms: Long): String {
    val hours = TimeUnit.MILLISECONDS.toHours(ms).toInt()
    val minutes = TimeUnit.MILLISECONDS.toMinutes(ms).toInt() % 60
    return if (hours > 0) {
        stringResource(R.string.duration_hours_minutes, hours, minutes)
    } else {
        stringResource(R.string.duration_minutes, minutes)
    }
}
