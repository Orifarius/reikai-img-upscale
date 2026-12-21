package reikai.reader.upscale

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/** The on-device upscaling settings, kept apart from Reikai's reader settings under their original keys. */
@Inject
@SingleIn(AppScope::class)
class UpscalePreferences(preferenceStore: PreferenceStore) {

    /** Upscale pages live in the high quality reader. */
    val enabled: Preference<Boolean> = preferenceStore.getBoolean("reikai_upscale_enabled", false)

    /** Upscale a chapter's pages on the NPU once it has downloaded. */
    val onDownload: Preference<Boolean> = preferenceStore.getBoolean("reikai_upscale_on_download", false)

    /** The model live upscaling uses. */
    val liveModelId: Preference<String> = preferenceStore.getString(
        "reikai_upscale_model_id",
        BuiltInUpscaleModels.DEFAULT_LIVE_ID,
    )

    /** The model upscaling on download uses. */
    val downloadModelId: Preference<String> = preferenceStore.getString(
        "reikai_upscale_download_model_id",
        BuiltInUpscaleModels.DEFAULT_DOWNLOAD_ID,
    )

    /** How many pages after the one on screen to upscale ahead. */
    val preloadCount: Preference<Int> = preferenceStore.getInt("reikai_upscale_preload_count", 2)

    /** Images at least this wide are left as they are (0: no limit). */
    val maxInputWidth: Preference<Int> = preferenceStore.getInt("reikai_upscale_max_input_width", 2000)
}
