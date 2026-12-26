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
import com.chmouel.liseur.data.koreader.KoreaderBookReport

/** The settings row that says what went between KOReader and this app, book by book when it is opened. */
@Composable
internal fun KoreaderHighlightsEntry(modifier: Modifier = Modifier) {
    val highlights = LocalContext.current.container.koreaderHighlights
    LaunchedEffect(highlights) { highlights.load() }
    val books by highlights.report.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }

    BackupActionRow(
        icon = { Icon(Icons.Outlined.BorderColor, contentDescription = null) },
        title = stringResource(R.string.koreader_highlights),
        subtitle = if (books.isEmpty()) stringResource(R.string.koreader_highlights_none) else counts(books),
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
                    Text("${book.title}\n${counts(listOf(book))}")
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

@Composable
private fun counts(books: List<KoreaderBookReport>): String {
    val brought = books.sumOf { it.brought }
    val sent = books.sumOf { it.sent }
    val waiting = books.sumOf { it.waiting }
    val skipped = books.sumOf { it.skipped.size }
    return if (skipped == 0) {
        stringResource(R.string.koreader_highlights_counts, brought, sent, waiting)
    } else {
        stringResource(R.string.koreader_highlights_counts_skipped, brought, sent, waiting, skipped)
    }
}
