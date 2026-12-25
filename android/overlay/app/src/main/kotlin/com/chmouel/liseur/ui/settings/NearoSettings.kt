package com.chmouel.liseur.ui.settings

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chmouel.liseur.R
import com.chmouel.liseur.container
import com.chmouel.liseur.data.nearo.NearoStatus

/** The settings row for sending reading progress to Nearo, and its key. */
@Composable
internal fun NearoSettingsEntry(modifier: Modifier = Modifier) {
    val container = LocalContext.current.container
    val nearo = container.nearoReading
    val status by nearo.status.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf(false) }

    ConnectionRow(
        icon = { Icon(Icons.Outlined.FileUpload, contentDescription = null) },
        title = stringResource(R.string.nearo_title),
        subtitle = nearoSubtitle(status),
        subtitleError = status.keyRefused,
        onClick = { editing = true },
        modifier = modifier,
    )
    if (editing) {
        NearoKeyDialog(
            connected = status.connected,
            accepts = nearo::accepts,
            onSave = { key ->
                editing = false
                container.launchAppWide { nearo.connect(key) }
            },
            onRemove = {
                editing = false
                container.launchAppWide { nearo.disconnect() }
            },
            onDismiss = { editing = false },
        )
    }
}

@Composable
private fun nearoSubtitle(status: NearoStatus): String {
    val sentAt = status.lastSentAt
    return when {
        !status.connected -> stringResource(R.string.nearo_not_connected)
        status.keyRefused -> stringResource(R.string.nearo_key_refused)
        status.waiting -> stringResource(R.string.nearo_waiting)
        sentAt == null -> stringResource(R.string.nearo_connected)
        else -> stringResource(
            R.string.nearo_last_sent,
            DateUtils.formatDateTime(
                LocalContext.current,
                sentAt,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
            ),
        )
    }
}

@Composable
private fun NearoKeyDialog(
    connected: Boolean,
    accepts: (String) -> Boolean,
    onSave: (String) -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Not saveable: a key does not belong in the saved instance state.
    var key by remember { mutableStateOf("") }
    var refused by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.nearo_title)) },
        text = {
            Column {
                Text(stringResource(R.string.nearo_explanation))
                OutlinedTextField(
                    value = key,
                    onValueChange = {
                        key = it
                        refused = false
                    },
                    label = { Text(stringResource(R.string.nearo_key)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    isError = refused,
                    supportingText = if (refused) {
                        { Text(stringResource(R.string.nearo_key_invalid)) }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (accepts(key)) onSave(key) else refused = true },
                enabled = key.isNotBlank(),
            ) { Text(stringResource(R.string.nearo_save)) }
        },
        dismissButton = {
            if (connected) {
                TextButton(onClick = onRemove) { Text(stringResource(R.string.nearo_stop)) }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}
