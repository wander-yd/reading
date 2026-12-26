package com.chmouel.liseur.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BorderColor
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chmouel.liseur.R
import com.chmouel.liseur.container

/** The settings row that says what came over from KOReader, book by book when it is opened. */
@Composable
internal fun KoreaderHighlightsEntry(modifier: Modifier = Modifier) {
    val highlights = LocalContext.current.container.koreaderHighlights
    LaunchedEffect(highlights) { highlights.load() }
    val books by highlights.report.collectAsStateWithLifecycle()
    val brought = books.sumOf { it.brought }
    val skipped = books.sumOf { it.skipped.size }
    var open by rememberSaveable { mutableStateOf(false) }

    BackupActionRow(
        icon = { Icon(Icons.Outlined.BorderColor, contentDescription = null) },
        title = stringResource(R.string.koreader_highlights),
        subtitle = when {
            books.isEmpty() -> stringResource(R.string.koreader_highlights_none)
            skipped == 0 -> stringResource(R.string.koreader_highlights_brought, brought)
            else -> stringResource(R.string.koreader_highlights_brought_skipped, brought, skipped)
        },
        enabled = true,
        onClick = { open = true },
        modifier = modifier,
    )
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.koreader_highlights)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.koreader_highlights_how))
                for (book in books) {
                    Text(stringResource(R.string.koreader_highlights_book, book.title, book.brought))
                    if (book.skipped.isNotEmpty()) {
                        Text(stringResource(R.string.koreader_highlights_skipped, book.skipped.size))
                        Text(book.skipped.joinToString("\n") { "· $it" })
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.dismiss)) } },
    )
}
