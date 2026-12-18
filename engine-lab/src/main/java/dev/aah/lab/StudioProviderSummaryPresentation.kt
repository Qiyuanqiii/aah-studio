package dev.aah.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class StudioPublishedSummary(val changeId: String, val attempt: Int, val text: String) {
    fun forConversation(record: StudioTaskRecord?, settings: ProviderSettings?): String? {
        val run = record?.run ?: return null
        val provider = settings ?: return null
        if (!provider.publicReasoningSummary || record.changeId != changeId || run.attempt != attempt ||
            run.kind != RunKind.MODEL || run.testsOnly || !record.scope.matches(provider)
        ) return null
        return text
    }
}

/** A single in-process presentation entry, never inserted into conversations or task files. */
internal object StudioProviderSummaryPresentation {
    private val latest = MutableStateFlow<StudioPublishedSummary?>(null)
    val current = latest.asStateFlow()

    fun publish(record: StudioTaskRecord, text: String) {
        val attempt = record.run?.attempt?.takeIf { it > 0 } ?: return
        if (record.status == StudioTaskStatus.RUNNING && text.isNotBlank() && text.length <= MAX_PROVIDER_SUMMARY_CHARS) {
            latest.value = StudioPublishedSummary(record.changeId, attempt, text)
        }
    }

    fun clear() {
        latest.value = null
    }
}

@Composable
internal fun StudioProviderSummaryCard(summary: String) {
    Surface(Modifier.fillMaxWidth(), color = LocalStudioVisuals.current.readingPanel, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.studio_provider_summary_heading), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleSmall)
            Text(summary, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
