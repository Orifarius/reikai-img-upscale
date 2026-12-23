package reikai.reader.upscale

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.Preference
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState as collectPreferenceAsState

/*
 * What on-device upscaling adds to Reikai's screens, kept here so each screen carries a call, not the UI.
 * Every one draws nothing where the app's upscaler is missing, as in a screen's own tests.
 */

/** Upscale on download and its model, for Settings > Downloads; [visible] as the screen shows manga rows. */
@Composable
fun rememberUpscaleDownloadItems(visible: Boolean): List<Preference> {
    val context = LocalContext.current
    val enhancer = remember(context) { ImageEnhancer.from(context) } ?: return emptyList()
    val preferences = enhancer.preferences
    val onDownload by preferences.onDownload.collectPreferenceAsState()
    val revision by enhancer.modelStore.revision.collectAsState()
    var models by remember { mutableStateOf(BuiltInUpscaleModels.ALL.associate { it.id to it.displayName }) }
    LaunchedEffect(revision) {
        val installed = withIOContext { enhancer.modelStore.listInstalledModels().map { it.first } }
        if (installed.isNotEmpty()) models = installed.associate { it.id to it.displayName }
    }
    return listOf(
        Preference.PreferenceItem.SwitchPreference(
            preference = preferences.onDownload,
            title = stringResource(MR.strings.pref_ai_upscaling_on_download),
            subtitle = stringResource(MR.strings.pref_ai_upscaling_on_download_summary),
            visible = visible,
        ),
        Preference.PreferenceItem.ListPreference(
            preference = preferences.downloadModelId,
            entries = mapOf(BuiltInUpscaleModels.AUTO_ID to stringResource(MR.strings.label_auto)) + models,
            title = stringResource(MR.strings.pref_ai_upscaling_download_model),
            subtitleProvider = { value, entries ->
                entries[value] ?: entries[BuiltInUpscaleModels.DEFAULT_DOWNLOAD_ID] ?: entries.values.firstOrNull().orEmpty()
            },
            visible = visible && onDownload,
        ),
    )
}

/** The chapter being upscaled on download, or null: the download queue shows it above its list. */
@Composable
fun rememberBatchUpscale(): ImageEnhancer.Status.BatchRunning? {
    val context = LocalContext.current
    val status = remember(context) { ImageEnhancer.from(context)?.status } ?: return null
    return status.collectAsState().value as? ImageEnhancer.Status.BatchRunning
}

/** The card for the chapter [status] upscales, [topPadding] below the top of the download queue. */
@Composable
fun UpscaleQueueCard(status: ImageEnhancer.Status.BatchRunning, topPadding: Dp) {
    val pageFraction = if (status.totalTiles > 0) status.doneTiles.toFloat() / status.totalTiles else 0f
    val fraction = ((status.pageIndex + pageFraction) / status.totalPages.coerceAtLeast(1)).coerceIn(0f, 1f)
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = topPadding + 8.dp, start = 12.dp, end = 12.dp, bottom = 4.dp),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(
                text = "NPU upscaling (${status.modelTag}): ${status.chapterName}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val tiles = if (status.totalTiles > 0) "tile ${status.doneTiles}/${status.totalTiles}" else "preparing…"
            Text(
                text = "Page ${status.pageIndex + 1}/${status.totalPages} · $tiles (${(fraction * 100f).toInt()}%)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
            )
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        }
    }
}
