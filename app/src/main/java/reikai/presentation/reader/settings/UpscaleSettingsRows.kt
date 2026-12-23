package reikai.presentation.reader.settings

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.webgpu.WebGpuViewer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Add
import mihon.icons.materialsymbols.rounded.Delete
import reikai.reader.upscale.BuiltInUpscaleModels
import reikai.reader.upscale.ImageEnhancer
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

private val maxWidthChoices = listOf(
    1600 to "1600 px",
    2000 to "2000 px",
    2560 to "2560 px",
    0 to null, // Unlimited
)

/**
 * Reader Filters-tab controls for on-device LiteRT Tensor G5 NPU image upscaling.
 */
@Composable
internal fun ColumnScope.MangaUpscaleSettings(viewerFlow: StateFlow<Viewer?>) {
    val viewer by viewerFlow.collectAsState()
    if (viewer !is WebGpuViewer) return

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // None where the sheet is drawn without the app, as in its own tests: nothing to set up there.
    val enhancer = remember(context) { ImageEnhancer.from(context) } ?: return
    val preferences = enhancer.preferences
    val modelStore = enhancer.modelStore

    val enabled by preferences.enabled.collectAsState()
    val onDownloadEnabled by preferences.onDownload.collectAsState()
    val selectedLiveModelId by preferences.liveModelId.collectAsState()
    val selectedDownloadModelId by preferences.downloadModelId.collectAsState()
    val preloadCount by preferences.preloadCount.collectAsState()
    val maxInputWidth by preferences.maxInputWidth.collectAsState()
    val status by enhancer.status.collectAsState()
    val modelRevision by modelStore.revision.collectAsState()

    var probeText by remember { mutableStateOf("") }
    var installedModels by remember { mutableStateOf(emptyList<reikai.reader.upscale.UpscaleModelSpec>()) }
    var cacheSizeText by remember { mutableStateOf("0 B") }
    var cacheRefreshTick by remember { mutableIntStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        probeText = withIOContext { enhancer.probeBackend().summary }
    }

    LaunchedEffect(modelRevision) {
        installedModels = withIOContext { modelStore.listInstalledModels().map { it.first } }
    }

    LaunchedEffect(cacheRefreshTick, status !is ImageEnhancer.Status.Running && status !is ImageEnhancer.Status.BatchRunning) {
        cacheSizeText = withIOContext { enhancer.cache.readableSize }
    }

    val pickModels = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val importedIds = mutableListOf<String>()
            for (uri in uris) {
                try {
                    importedIds += modelStore.importModel(uri).id
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Upscale model import failed" }
                    errorMessage = e.message ?: e.toString()
                }
            }
            if (importedIds.isEmpty()) return@launch
            // Read afresh: the list on screen lags the imports, and each role needs the models now on disk.
            val installedIds = withIOContext { modelStore.listInstalledModels().mapTo(HashSet()) { it.first.id } }
            BuiltInUpscaleModels.afterImport(
                selected = preferences.liveModelId.get(),
                roleDefault = BuiltInUpscaleModels.DEFAULT_LIVE_ID,
                installed = installedIds,
                imported = importedIds,
            )?.let(preferences.liveModelId::set)
            BuiltInUpscaleModels.afterImport(
                selected = preferences.downloadModelId.get(),
                roleDefault = BuiltInUpscaleModels.DEFAULT_DOWNLOAD_ID,
                installed = installedIds,
                imported = importedIds,
            )?.let(preferences.downloadModelId::set)
        }
    }

    errorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { errorMessage = null },
            confirmButton = {
                TextButton(onClick = { errorMessage = null }) {
                    Text(stringResource(MR.strings.action_ok))
                }
            },
            title = { Text(stringResource(MR.strings.upscale_model_invalid)) },
            text = {
                SelectionContainer(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = message,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
        )
    }

    HeadingItem(MR.strings.pref_ai_upscaling)

    val statusSuffix = when (val s = status) {
        ImageEnhancer.Status.Idle -> ""
        is ImageEnhancer.Status.Running -> " · Upscaling ${s.doneTiles}/${s.totalTiles} tiles"
        is ImageEnhancer.Status.BatchRunning -> {
            val tilePart = if (s.totalTiles > 0) "tile ${s.doneTiles}/${s.totalTiles}" else "preparing…"
            " · Auto-upscaling ${s.chapterName} (${s.pageIndex + 1}/${s.totalPages}, $tilePart)"
        }
        is ImageEnhancer.Status.Done -> " · ${s.summary}"
        is ImageEnhancer.Status.Skipped -> " · ${s.reason}"
        is ImageEnhancer.Status.Error -> " · Error: ${s.message}"
    }
    if (probeText.isNotEmpty()) {
        Text(
            text = "$probeText$statusSuffix",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(
                horizontal = SettingsItemsPaddings.Horizontal,
                vertical = 2.dp,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }

    CheckboxItem(
        label = stringResource(MR.strings.pref_ai_upscaling_enable),
        pref = preferences.enabled,
    )

    if (enabled && installedModels.isNotEmpty()) {
        UpscaleModelRadioGroup(
            title = stringResource(MR.strings.pref_ai_upscaling_live_model),
            models = installedModels,
            selectedModelId = selectedLiveModelId,
            onSelect = { preferences.liveModelId.set(it) },
            onDeleteCustom = { spec ->
                scope.launch { withIOContext { modelStore.deleteModel(spec) } }
            },
        )
    }

    if (enabled) {
        SliderItem(
            value = preloadCount.coerceIn(0, 5),
            valueRange = 0..5,
            label = stringResource(MR.strings.pref_ai_upscaling_preload),
            valueString = preloadCount.coerceIn(0, 5).toString(),
            onChange = { preferences.preloadCount.set(it) },
            pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
    }

    CheckboxItem(
        label = stringResource(MR.strings.pref_ai_upscaling_on_download),
        pref = preferences.onDownload,
    )

    if (onDownloadEnabled && installedModels.isNotEmpty()) {
        UpscaleModelRadioGroup(
            title = stringResource(MR.strings.pref_ai_upscaling_download_model),
            models = installedModels,
            selectedModelId = selectedDownloadModelId,
            autoSummary = stringResource(MR.strings.pref_ai_upscaling_auto_model_summary),
            onSelect = { preferences.downloadModelId.set(it) },
            onDeleteCustom = { spec ->
                scope.launch { withIOContext { modelStore.deleteModel(spec) } }
            },
        )
    }

    if (installedModels.isEmpty()) {
        Text(
            text = stringResource(MR.strings.pref_ai_upscaling_no_models),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(
                horizontal = SettingsItemsPaddings.Horizontal,
                vertical = 4.dp,
            ),
        )
    }

    if (enabled || onDownloadEnabled) {
        SettingsChipRow(MR.strings.pref_ai_upscaling_max_width) {
            maxWidthChoices.map { (value, label) ->
                FilterChip(
                    selected = maxInputWidth == value,
                    onClick = { preferences.maxInputWidth.set(value) },
                    label = {
                        Text(label ?: stringResource(MR.strings.pref_ai_upscaling_unlimited))
                    },
                )
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsItemsPaddings.Horizontal - MaterialTheme.padding.small),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = {
                try {
                    pickModels.launch(arrayOf("*/*"))
                } catch (e: ActivityNotFoundException) {
                    errorMessage = e.message ?: e.toString()
                }
            },
        ) {
            Icon(imageVector = MaterialSymbols.Rounded.Add, contentDescription = null)
            Text(
                text = stringResource(MR.strings.action_import_upscale_model),
                modifier = Modifier.padding(start = MaterialTheme.padding.small),
            )
        }

        TextButton(
            onClick = {
                scope.launch {
                    withIOContext {
                        // Only the reader's jobs refill this cache: a download being upscaled carries on.
                        enhancer.cancelReaderJobs()
                        enhancer.cache.clear()
                    }
                    cacheRefreshTick++
                }
            },
        ) {
            Text(stringResource(MR.strings.action_clear_upscale_cache, cacheSizeText))
        }
    }
}

@Composable
private fun UpscaleModelRadioGroup(
    title: String,
    models: List<reikai.reader.upscale.UpscaleModelSpec>,
    selectedModelId: String,
    onSelect: (String) -> Unit,
    onDeleteCustom: (reikai.reader.upscale.UpscaleModelSpec) -> Unit,
    /** What the automatic choice does, for a role that has one. */
    autoSummary: String? = null,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(
            start = SettingsItemsPaddings.Horizontal,
            end = SettingsItemsPaddings.Horizontal,
            top = 6.dp,
            bottom = 2.dp,
        ),
    )
    val isAuto = autoSummary != null && selectedModelId == BuiltInUpscaleModels.AUTO_ID
    val activeId = models.firstOrNull { it.id == selectedModelId }?.id ?: models.first().id
    if (autoSummary != null) {
        UpscaleModelRow(
            name = stringResource(MR.strings.label_auto),
            summary = autoSummary,
            selected = isAuto,
            onSelect = { onSelect(BuiltInUpscaleModels.AUTO_ID) },
        )
    }
    models.forEach { spec ->
        UpscaleModelRow(
            name = spec.displayName,
            summary = spec.subtitle,
            selected = !isAuto && spec.id == activeId,
            onSelect = { onSelect(spec.id) },
            onDelete = { onDeleteCustom(spec) }.takeIf { spec.isCustom },
        )
    }
}

@Composable
private fun UpscaleModelRow(
    name: String,
    summary: String,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(
                start = SettingsItemsPaddings.Horizontal - 12.dp,
                end = MaterialTheme.padding.small,
                top = 3.dp,
                bottom = 3.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = onSelect,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 4.dp),
        ) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onDelete != null) {
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Delete,
                    contentDescription = stringResource(MR.strings.action_delete),
                )
            }
        }
    }
}
