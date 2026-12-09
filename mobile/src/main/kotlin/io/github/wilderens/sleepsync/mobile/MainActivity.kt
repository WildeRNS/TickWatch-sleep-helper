package io.github.wilderens.sleepsync.mobile

import android.app.TimePickerDialog
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.wilderens.sleepsync.mobile.data.SettingsRepository
import io.github.wilderens.sleepsync.mobile.data.SleepRepository
import io.github.wilderens.sleepsync.shared.SleepSchedule
import io.github.wilderens.sleepsync.shared.SleepSession
import io.github.wilderens.sleepsync.shared.SleepStage
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { MobileApp() } }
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

    fun persist(updated: SleepSchedule) {
        settings.updateLocal(updated)
        scope.launch { settings.push() }
    }

    LaunchedEffect(Unit) {
        settings.request()
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("TicWatch sleep helper") }) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { ScheduleCard(schedule, synced, ::persist) }

            if (sessions.isEmpty()) {
                item { EmptyHint() }
            } else {
                items(sessions, key = { it.sessionId }) { session ->
                    SessionCard(session)
                }
            }
        }
    }
}

@Composable
private fun ScheduleCard(
    schedule: SleepSchedule,
    synced: Boolean,
    onChange: (SleepSchedule) -> Unit,
) {
    val context = LocalContext.current

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Автоматичне відслідковування",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Відслідковувати сон за розкладом", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = schedule.enabled,
                    onCheckedChange = { onChange(schedule.copy(enabled = it)) },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { pickTime(context, schedule.startMinuteOfDay) { onChange(schedule.copy(startMinuteOfDay = it)) } },
                ) {
                    Text("Початок ${schedule.startLabel}")
                }
                OutlinedButton(
                    onClick = { pickTime(context, schedule.endMinuteOfDay) { onChange(schedule.copy(endMinuteOfDay = it)) } },
                ) {
                    Text("Кінець ${schedule.endLabel}")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Не турбувати під час сну", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = schedule.dndWhileSleeping,
                    onCheckedChange = { onChange(schedule.copy(dndWhileSleeping = it)) },
                )
            }

            Text(
                text = if (synced) {
                    "Синхронізовано з годинником"
                } else {
                    "Годинник недоступний — зміни застосуються, коли він буде в мережі"
                },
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
        Text("Даних ще немає", style = MaterialTheme.typography.titleMedium)
        Text(
            "Запусти трекінг на годиннику TicWatch або увімкни автоматичний режим — сесія прийде сюди сама.",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun SessionCard(session: SleepSession) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = SimpleDateFormat("d MMMM, HH:mm", Locale.getDefault()).format(Date(session.startUtcMs)),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Тривалість: ${formatDuration(session.durationMs)}",
                style = MaterialTheme.typography.bodyMedium,
            )
            session.avgHeartRate?.let {
                Text("Середній пульс: $it уд/хв", style = MaterialTheme.typography.bodyMedium)
            }
            StageBar(session)
            Text(text = stageSummary(session), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Смуга стадій: ширина пропорційна часу в кожній стадії. */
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

/** Системний діалог вибору часу: стабільний API, без зайвих залежностей. */
private fun pickTime(context: Context, minuteOfDay: Int, onPick: (Int) -> Unit) {
    TimePickerDialog(
        context,
        { _, hour, minute -> onPick(hour * 60 + minute) },
        minuteOfDay / 60,
        minuteOfDay % 60,
        true,
    ).show()
}

private fun stageLabel(stage: SleepStage): String = when (stage) {
    SleepStage.AWAKE -> "неспання"
    SleepStage.LIGHT -> "легкий"
    SleepStage.DEEP -> "глибокий"
    SleepStage.REM -> "REM"
}

private fun stageSummary(session: SleepSession): String =
    session.timeInStageMs.entries
        .sortedByDescending { it.value }
        .joinToString(" · ") { (stage, ms) -> "${stageLabel(stage)} ${formatDuration(ms)}" }

private fun formatDuration(ms: Long): String {
    val hours = TimeUnit.MILLISECONDS.toHours(ms)
    val minutes = TimeUnit.MILLISECONDS.toMinutes(ms) % 60
    return if (hours > 0) "${hours} год ${minutes} хв" else "$minutes хв"
}
