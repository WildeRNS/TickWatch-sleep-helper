package io.github.wilderns.sleepsync.wear

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimePicker
import androidx.wear.compose.material3.TimePickerType
import io.github.wilderns.sleepsync.shared.SleepSchedule
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.shared.ble.QuietSync
import io.github.wilderns.sleepsync.wear.ble.BleBridgeServer
import io.github.wilderns.sleepsync.wear.dnd.DndController
import io.github.wilderns.sleepsync.wear.schedule.ChargingState
import io.github.wilderns.sleepsync.wear.schedule.ScheduleCoordinator
import io.github.wilderns.sleepsync.wear.schedule.SleepScheduler
import io.github.wilderns.sleepsync.wear.sleep.SleepTrackingService
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.LocalTime
import java.util.Date
import java.util.Locale

private enum class TimeTarget { START, END, SILENT_START, SILENT_END }

private const val UI_TAG = "SleepAppUi"

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { WearApp() }
    }

    override fun onResume() {
        super.onResume()
        TrackingState.charging.value = ChargingState.isCharging(this)
        SleepScheduler(this).applyCurrentState()
    }
}

@Composable
fun WearApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val coordinator = remember { ScheduleCoordinator(context) }
    val dnd = remember { DndController(context) }

    val schedule by TrackingState.schedule.collectAsStateWithLifecycle()
    var pickerTarget by remember { mutableStateOf<TimeTarget?>(null) }
    var dndAccess by remember { mutableStateOf(dnd.hasAccess()) }
    val syncQuiet by QuietSync.enabled.collectAsStateWithLifecycle()

    val running by TrackingState.running.collectAsStateWithLifecycle()
    val motion by TrackingState.motionSamples.collectAsStateWithLifecycle()
    val status by TrackingState.status.collectAsStateWithLifecycle()
    val pending by TrackingState.pendingSessions.collectAsStateWithLifecycle()
    val lastSync by TrackingState.lastSyncMs.collectAsStateWithLifecycle()
    val nextRun by TrackingState.nextRunMs.collectAsStateWithLifecycle()
    val charging by TrackingState.charging.collectAsStateWithLifecycle()
    val dndActive by TrackingState.dndActive.collectAsStateWithLifecycle()
    val silentActive by TrackingState.silentModeActive.collectAsStateWithLifecycle()
    val asleepNow by TrackingState.asleep.collectAsStateWithLifecycle()

    val grantedStatus = stringResource(R.string.status_permissions_granted)
    val missingStatus = stringResource(R.string.status_permissions_missing)

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val motion = grants[Manifest.permission.ACTIVITY_RECOGNITION] ?: false
        TrackingState.status.value = if (motion) grantedStatus else missingStatus
    }

    // Ask on first screen, not only when tracking starts: the bridge needs its grants to advertise.
    LaunchedEffect(Unit) {
        val missing = requiredPermissions()
            .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    fun persist(updated: SleepSchedule) {
        TrackingState.schedule.value = updated
        coordinator.apply(updated)
        scope.launch { coordinator.publish(updated) }
    }

    LaunchedEffect(Unit) {
        TrackingState.pendingSessions.value = BleBridgeServer.get(context).pending()
        TrackingState.schedule.value = coordinator.current()
        // A finished night must reach the phone without the wearer hunting for the retry button:
        // delivery is retried as soon as the app is opened and the watch actually runs in foreground.
        if ((TrackingState.pendingSessions.value > 0) && !TrackingState.running.value) {
            runCatching { SleepTrackingService.flush(context) }
                .onFailure { Log.w(UI_TAG, "Queue flush failed at start", it) }
        }
    }

    // The permission is granted outside the app (adb or system settings), so refresh it on resume —
    // otherwise the "grant access" hint would stay on screen after the user grants it.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                dndAccess = dnd.hasAccess()
                Log.i(UI_TAG, "DND access granted: $dndAccess")
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    AppScaffold {
        when (pickerTarget) {
            TimeTarget.START -> TimePicker(
                initialTime = LocalTime.of(schedule.startMinuteOfDay / 60, schedule.startMinuteOfDay % 60),
                onTimePicked = { time ->
                    persist(schedule.copy(startMinuteOfDay = time.hour * 60 + time.minute))
                    pickerTarget = null
                },
                timePickerType = TimePickerType.HoursMinutes24H,
            )

            TimeTarget.END -> TimePicker(
                initialTime = LocalTime.of(schedule.endMinuteOfDay / 60, schedule.endMinuteOfDay % 60),
                onTimePicked = { time ->
                    persist(schedule.copy(endMinuteOfDay = time.hour * 60 + time.minute))
                    pickerTarget = null
                },
                timePickerType = TimePickerType.HoursMinutes24H,
            )

            TimeTarget.SILENT_START -> TimePicker(
                initialTime = LocalTime.of(
                    schedule.silentStartMinuteOfDay / 60,
                    schedule.silentStartMinuteOfDay % 60,
                ),
                onTimePicked = { time ->
                    persist(schedule.copy(silentStartMinuteOfDay = time.hour * 60 + time.minute))
                    pickerTarget = null
                },
                timePickerType = TimePickerType.HoursMinutes24H,
            )

            TimeTarget.SILENT_END -> TimePicker(
                initialTime = LocalTime.of(
                    schedule.silentEndMinuteOfDay / 60,
                    schedule.silentEndMinuteOfDay % 60,
                ),
                onTimePicked = { time ->
                    persist(schedule.copy(silentEndMinuteOfDay = time.hour * 60 + time.minute))
                    pickerTarget = null
                },
                timePickerType = TimePickerType.HoursMinutes24H,
            )

            null -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = status.ifEmpty { stringResource(R.string.status_ready) },
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
                if (running) {
                    Text(
                        text = stringResource(
                            if (asleepNow) R.string.text_asleep else R.string.text_awake,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = stringResource(R.string.text_motion, motion),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (charging) {
                    Text(
                        text = stringResource(R.string.text_charging),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }
                if (dndActive) {
                    Text(text = stringResource(R.string.text_dnd_active), style = MaterialTheme.typography.bodySmall)
                }
                if (silentActive) {
                    Text(text = stringResource(R.string.text_silent_active), style = MaterialTheme.typography.bodySmall)
                }
                lastSync?.let {
                    Text(
                        text = stringResource(
                            R.string.text_sync,
                            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it)),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (pending > 0) {
                    Text(
                        text = stringResource(R.string.text_pending_sessions, pending),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                Text(text = stringResource(R.string.label_auto_sleep), style = MaterialTheme.typography.bodySmall)
                SwitchButton(
                    checked = schedule.enabled,
                    onCheckedChange = { enabled -> persist(schedule.copy(enabled = enabled)) },
                    label = { Text(stringResource(R.string.label_switch_state)) },
                )
                Button(onClick = { pickerTarget = TimeTarget.START }) {
                    Text(stringResource(R.string.button_start_time, schedule.startLabel))
                }
                Button(onClick = { pickerTarget = TimeTarget.END }) {
                    Text(stringResource(R.string.button_end_time, schedule.endLabel))
                }
                nextRun?.let {
                    Text(
                        text = stringResource(
                            R.string.text_start_at,
                            SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(it)),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }

                Text(text = stringResource(R.string.label_dnd), style = MaterialTheme.typography.bodySmall)
                SwitchButton(
                    checked = schedule.dndWhileSleeping,
                    onCheckedChange = { dndEnabled -> persist(schedule.copy(dndWhileSleeping = dndEnabled)) },
                    label = { Text(stringResource(R.string.label_dnd)) },
                )
                if (!dndAccess) {
                    Text(
                        text = stringResource(R.string.dnd_no_access),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = stringResource(R.string.dnd_no_access_hint),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                    val dndSettingsMissingStatus = stringResource(R.string.status_dnd_settings_missing)
                    val settingsIntent = remember { dnd.settingsIntent() }
                    if (settingsIntent != null) {
                        Button(
                            onClick = {
                                val opened = runCatching { context.startActivity(settingsIntent) }.isSuccess
                                dndAccess = dnd.hasAccess()
                                if (!opened) {
                                    TrackingState.status.value = dndSettingsMissingStatus
                                }
                            },
                        ) {
                            Text(stringResource(R.string.button_open_settings))
                        }
                    }
                }

                Text(text = stringResource(R.string.label_silent_mode), style = MaterialTheme.typography.bodySmall)
                SwitchButton(
                    checked = schedule.silentModeEnabled,
                    onCheckedChange = { silentOn -> persist(schedule.copy(silentModeEnabled = silentOn)) },
                    label = { Text(stringResource(R.string.label_switch_state)) },
                )
                Button(onClick = { pickerTarget = TimeTarget.SILENT_START }) {
                    Text(stringResource(R.string.button_silent_start, schedule.silentStartLabel))
                }
                Button(onClick = { pickerTarget = TimeTarget.SILENT_END }) {
                    Text(stringResource(R.string.button_silent_end, schedule.silentEndLabel))
                }
                if (schedule.silentModeEnabled) {
                    Text(
                        text = stringResource(R.string.hint_silent_mode),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }

                Text(text = stringResource(R.string.label_sync_modes), style = MaterialTheme.typography.bodySmall)
                SwitchButton(
                    checked = syncQuiet,
                    onCheckedChange = { value ->
                        QuietSync.store(context, value)
                        BleBridgeServer.get(context).send(
                            BridgeMessage.Settings(
                                syncQuiet = value,
                                atUtcMs = QuietSync.changedAt(),
                                origin = BridgeMessage.ORIGIN_WATCH,
                            ),
                        )
                    },
                    label = { Text(stringResource(R.string.label_switch_state)) },
                )
                Text(
                    text = stringResource(R.string.hint_sync_modes),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )

                Button(
                    onClick = {
                        if (running) {
                            SleepTrackingService.stop(context)
                        } else {
                            val missing = requiredPermissions()
                                .filter {
                                    ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                                }
                            if (missing.isNotEmpty()) {
                                permissionLauncher.launch(missing.toTypedArray())
                            } else {
                                SleepTrackingService.start(context)
                            }
                        }
                    },
                ) {
                    Text(stringResource(if (running) R.string.button_stop else R.string.button_start_sleep))
                }
                if (pending > 0) {
                    Button(onClick = { SleepTrackingService.flush(context) }) {
                        Text(stringResource(R.string.button_retry_send))
                    }
                }
            }
        }
    }
}

private fun requiredPermissions(): List<String> = buildList {
    // No BODY_SENSORS: the tracker no longer reads the pulse, and that permission carries a
    // "foreground" app-op that fails sensor registration in the background without a clear error.
    add(Manifest.permission.ACTIVITY_RECOGNITION)
    // The BLE bridge starts from the Application, long before any tracking session: on a fresh
    // install nothing else asks for these, and the peripheral then stays down with only a log line.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.BLUETOOTH_ADVERTISE)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
}
