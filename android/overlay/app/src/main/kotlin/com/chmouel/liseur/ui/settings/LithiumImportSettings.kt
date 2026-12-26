package com.chmouel.liseur.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chmouel.liseur.R
import com.chmouel.liseur.container
import com.chmouel.liseur.data.library.LithiumImportState
import com.chmouel.liseur.ui.launchPicker

/** The settings row that brings reading places over from a Lithium backup. */
@Composable
internal fun LithiumImportEntry(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val container = context.container
    val importer = container.lithiumImport
    val state by importer.state.collectAsStateWithLifecycle()
    // Android knows no type for .libak files, so any file can be picked.
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) container.launchAppWide { importer.import(uri) }
    }
    val running = state == LithiumImportState.Running

    BackupActionRow(
        icon = { Icon(Icons.Outlined.FileOpen, contentDescription = null) },
        title = stringResource(R.string.lithium_import),
        subtitle = stringResource(if (running) R.string.lithium_import_running else R.string.lithium_import_detail),
        enabled = !running,
        onClick = { picker.launchPicker(context, arrayOf("*/*")) },
        modifier = modifier,
    )
    when (val result = state) {
        LithiumImportState.Idle, LithiumImportState.Running -> Unit
        LithiumImportState.Unreadable -> ResultDialog(importer::dismiss) {
            Text(stringResource(R.string.lithium_import_unreadable))
        }
        is LithiumImportState.Done -> ResultDialog(importer::dismiss) {
            Text(stringResource(R.string.lithium_import_moved, result.moved.size))
            Titles(result.moved)
            if (result.kept.isNotEmpty()) {
                Text(stringResource(R.string.lithium_import_kept, result.kept.size))
                Titles(result.kept)
            }
            if (result.failed.isNotEmpty()) {
                Text(stringResource(R.string.lithium_import_failed, result.failed.size))
                Titles(result.failed)
            }
            if (result.missing > 0) Text(stringResource(R.string.lithium_import_missing, result.missing))
        }
    }
}

@Composable
private fun Titles(titles: List<String>) {
    if (titles.isNotEmpty()) Text(titles.joinToString("\n") { "· $it" })
}

@Composable
private fun ResultDialog(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.lithium_import)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { content() }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.dismiss)) } },
    )
}
