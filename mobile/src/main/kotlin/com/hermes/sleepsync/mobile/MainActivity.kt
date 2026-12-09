package com.hermes.sleepsync.mobile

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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hermes.sleepsync.mobile.data.SleepRepository
import com.hermes.sleepsync.shared.SleepSession
import com.hermes.sleepsync.shared.SleepStage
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
    val repository = SleepRepository.get(context)
    val sessions by repository.sessions.collectAsStateWithLifecycle()

    Scaffold(
        topBar = { TopAppBar(title = { Text("Сон з годинника") }) },
    ) { innerPadding ->
        if (sessions.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Даних ще немає", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Запусти трекінг на годиннику TicWatch і зупини його вранці — " +
                        "сесія прийде сюди автоматично.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(sessions, key = { it.sessionId }) { session ->
                    SessionCard(session)
                }
            }
        }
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stageSummary(session),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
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
