package io.github.wilderens.sleepsync.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.wilderens.sleepsync.mobile.R
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantClient
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantSettings
import io.github.wilderens.sleepsync.shared.ha.PublishMode
import kotlinx.coroutines.launch

/**
 * Home Assistant settings: address, token and the helpers the app writes to.
 *
 * The token is typed once and then only shown masked; it is stored in the app's private preferences
 * and never written to the log.
 */
@Composable
fun HomeAssistantCard(
    settings: HomeAssistantSettings,
    onSave: (HomeAssistantSettings) -> Unit,
) {
    var draft by remember(settings) { mutableStateOf(settings) }
    var status by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun commit(next: HomeAssistantSettings) {
        draft = next
        onSave(next)
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.ha_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.ha_enabled), style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = draft.enabled,
                    onCheckedChange = { commit(draft.copy(enabled = it)) },
                )
            }

            OutlinedTextField(
                value = draft.baseUrl,
                onValueChange = { draft = draft.copy(baseUrl = it) },
                label = { Text(stringResource(R.string.ha_url)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = draft.token,
                onValueChange = { draft = draft.copy(token = it) },
                label = { Text(stringResource(R.string.ha_token)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.ha_mode_helpers), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.ha_mode_hint), style = MaterialTheme.typography.bodySmall)
                }
                Switch(
                    checked = draft.mode == PublishMode.HELPERS,
                    onCheckedChange = {
                        commit(draft.copy(mode = if (it) PublishMode.HELPERS else PublishMode.STATE))
                    },
                )
            }

            Text(
                text = stringResource(R.string.ha_entities),
                style = MaterialTheme.typography.labelLarge,
            )
            when (draft.mode) {
                PublishMode.STATE -> OutlinedTextField(
                    value = draft.sleepEntity,
                    onValueChange = { draft = draft.copy(sleepEntity = it) },
                    label = { Text(stringResource(R.string.ha_entity_state)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                PublishMode.HELPERS -> {
                    OutlinedTextField(
                        value = draft.booleanEntity,
                        onValueChange = { draft = draft.copy(booleanEntity = it) },
                        label = { Text(stringResource(R.string.ha_entity_boolean)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.sinceEntity,
                        onValueChange = { draft = draft.copy(sinceEntity = it) },
                        label = { Text(stringResource(R.string.ha_entity_since)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.minutesEntity,
                        onValueChange = { draft = draft.copy(minutesEntity = it) },
                        label = { Text(stringResource(R.string.ha_entity_minutes)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        commit(draft)
                        checking = true
                        status = null
                        scope.launch {
                            val result = HomeAssistantClient(draft).ping()
                            status = when (result) {
                                is HomeAssistantClient.Result.Success ->
                                    "Connected"
                                is HomeAssistantClient.Result.Failure ->
                                    "Error: ${result.message}"
                            }
                            checking = false
                        }
                    },
                    enabled = !checking,
                ) {
                    Text(stringResource(R.string.ha_test))
                }
                OutlinedButton(onClick = { commit(draft) }) {
                    Text(stringResource(R.string.ha_save))
                }
            }

            status?.let {
                Text(text = it, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                text = stringResource(R.string.ha_hint),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
