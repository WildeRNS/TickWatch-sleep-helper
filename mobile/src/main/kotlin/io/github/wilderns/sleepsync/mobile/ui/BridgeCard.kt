package io.github.wilderns.sleepsync.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.wilderns.sleepsync.mobile.R

/**
 * State of the BLE link to the watch plus the one switch the bridge must not decide for the user:
 * whether DND and silent mode are mirrored between the two devices.
 */
@Composable
fun BridgeCard(
    linked: Boolean,
    syncQuiet: Boolean,
    richNotification: Boolean,
    onSyncQuietChange: (Boolean) -> Unit,
    onRichNotificationChange: (Boolean) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.bridge_section), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(if (linked) R.string.bridge_linked else R.string.bridge_searching),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.bridge_sync_modes), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.bridge_sync_hint), style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = syncQuiet, onCheckedChange = onSyncQuietChange)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.bridge_switch_rich), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.bridge_switch_rich_hint), style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = richNotification, onCheckedChange = onRichNotificationChange)
            }
        }
    }
}
