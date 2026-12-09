package io.github.wilderens.sleepsync.wear

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimePicker
import androidx.wear.compose.material3.TimePickerType
import io.github.wilderens.sleepsync.shared.SleepSchedule
import io.github.wilderens.sleepsync.wear.dnd.DndController
import io.github.wilderens.sleepsync.wear.schedule.ChargingState
import io.github.wilderens.sleepsync.wear.schedule.ScheduleCoordinator
import io.github.wilderens.sleepsync.wear.schedule.SleepScheduler
import io.github.wilderens.sleepsync.wear.sleep.SleepTrackingService
import io.github.wilderens.sleepsync.wear.sync.PendingQueue
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.LocalTime
import java.util.Date
import java.util.Locale

private enum class TimeTarget { START, END }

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

    var schedule by remember { mutableStateOf(coordinator.current()) }
    var pickerTarget by remember { mutableStateOf<TimeTarget?>(null) }
    var dndAccess by remember { mutableStateOf(dnd.hasAccess()) }

    val running by TrackingState.running.collectAsStateWithLifecycle()
    val motion by TrackingState.motionSamples.collectAsStateWithLifecycle()
    val pulse by TrackingState.pulseSamples.collectAsStateWithLifecycle()
    val status by TrackingState.status.collectAsStateWithLifecycle()
    val pending by TrackingState.pendingSessions.collectAsStateWithLifecycle()
    val lastSync by TrackingState.lastSyncMs.collectAsStateWithLifecycle()
    val nextRun by TrackingState.nextRunMs.collectAsStateWithLifecycle()
    val charging by TrackingState.charging.collectAsStateWithLifecycle()
    val dndActive by TrackingState.dndActive.collectAsStateWithLifecycle()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val bodySensors = grants[Manifest.permission.BODY_SENSORS] ?: false
        TrackingState.status.value = if (bodySensors) {
            "Дозволи надано"
        } else {
            "Без BODY_SENSORS пульс недоступний"
        }
    }

    fun persist(updated: SleepSchedule) {
        schedule = updated
        coordinator.apply(updated)
        scope.launch { coordinator.publish(updated) }
    }

    LaunchedEffect(Unit) {
        TrackingState.pendingSessions.value = PendingQueue(context).size()
        dndAccess = dnd.hasAccess()
        schedule = coordinator.current()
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

            null -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Sleep helper",
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
                if (running) {
                    Text(text = "рух: $motion · пульс: $pulse", style = MaterialTheme.typography.bodySmall)
                }
                if (charging) {
                    Text(text = "На зарядці — запис вимкнено", style = MaterialTheme.typography.bodySmall)
                }
                if (dndActive) {
                    Text(text = "Не турбувати: увімкнено", style = MaterialTheme.typography.bodySmall)
                }
                lastSync?.let {
                    Text(
                        text = "Синхро: ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it))}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (pending > 0) {
                    Text(text = "У черзі сесій: $pending", style = MaterialTheme.typography.bodySmall)
                }

                Text(text = "Автоматичний сон", style = MaterialTheme.typography.bodySmall)
                SwitchButton(
                    checked = schedule.enabled,
                    onCheckedChange = { enabled -> persist(schedule.copy(enabled = enabled)) },
                    label = { Text("Увімкнено / вимкнено") },
                )
                Button(onClick = { pickerTarget = TimeTarget.START }) {
                    Text("Початок: ${schedule.startLabel}")
                }
                Button(onClick = { pickerTarget = TimeTarget.END }) {
                    Text("Кінець: ${schedule.endLabel}")
                }
                nextRun?.let {
                    Text(
                        text = "Старт ${SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(it))}",
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }

                Text(text = "Не турбувати під час сну", style = MaterialTheme.typography.bodySmall)
                SwitchButton(
                    checked = schedule.dndWhileSleeping,
                    onCheckedChange = { dndEnabled -> persist(schedule.copy(dndWhileSleeping = dndEnabled)) },
                    label = { Text("Не турбувати") },
                )
                if (!dndAccess) {
                    Button(
                        onClick = {
                            runCatching { context.startActivity(dnd.accessSettingsIntent()) }
                            dndAccess = dnd.hasAccess()
                        },
                    ) {
                        Text("Дати доступ до DND")
                    }
                }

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
                    Text(if (running) "Зупинити" else "Почати сон")
                }
                if (pending > 0) {
                    Button(onClick = { SleepTrackingService.flush(context) }) { Text("Повторити відправку") }
                }
            }
        }
    }
}

private fun requiredPermissions(): List<String> = buildList {
    add(Manifest.permission.BODY_SENSORS)
    add(Manifest.permission.ACTIVITY_RECOGNITION)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
}
