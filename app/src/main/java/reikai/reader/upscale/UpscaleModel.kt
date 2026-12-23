package reikai.reader.upscale

/**
 * Tensor I/O element type expected by a compiled LiteRT upscaling model.
 */
enum class UpscaleIoType {
    FLOAT32,
    INT8,
}

/**
 * Specification for an on-device image upscaling model.
 *
 * Precompiled NPU binaries are never stored in the repository; [fileName] identifies the
 * corresponding `.tflite` file inside [UpscaleModelStore].
 */
data class UpscaleModelSpec(
    val id: String,
    val displayName: String,
    val shortTag: String,
    val subtitle: String,
    val fileName: String,
    val tileSize: Int = 256,
    val pad: Int = 8,
    val scale: Int = 2,
    val ioType: UpscaleIoType = UpscaleIoType.FLOAT32,
    val inScale: Float = 1f,
    val inZeroPoint: Int = 0,
    val outScale: Float = 1f,
    val outZeroPoint: Int = 0,
    /** Holds the output to the page's own colours; for a model that shifts them. See [ColorMatch]. */
    val matchColor: Boolean = false,
    val isCustom: Boolean = false,
) {
    val stride: Int
        get() = tileSize - 2 * pad

    /** Names this model's results in the cache: the colour match changes them. */
    val cacheId: String
        get() = if (matchColor) "$id+color" else id
}

/**
 * Curated catalog of verified Tensor G5 AOT-compiled 2x manga/webtoon upscaling models,
 * benchmarked on Pixel 10 Pro XL across color webtoons and B&W screentone manga.
 */
object BuiltInUpscaleModels {
    /** Ultra-fast default for live reading (~5 ms/tile, ~1.7 s per 900x10417 webtoon strip). */
    const val DEFAULT_LIVE_ID = "artcnn_c4f32_ds_x2_half"

    /** Flagship quality default for post-download upscaling (~52 ms/tile, FP16 RGB, 0.00 color drift). */
    const val DEFAULT_DOWNLOAD_ID = "artcnn_r8f64_rgb_x2_half"

    /** Smooths text and line art, which suits webtoons; ArtCNN keeps the screentones of paged manga better. */
    const val LONG_STRIP_ID = "realesrgan_animevideov3_x2_half"

    /** Not a model but a choice of the download model: [LONG_STRIP_ID] or [DEFAULT_DOWNLOAD_ID], by the chapter. */
    const val AUTO_ID = "auto"

    const val DEFAULT_ID = DEFAULT_LIVE_ID

    val ALL: List<UpscaleModelSpec> = listOf(
        UpscaleModelSpec(
            id = DEFAULT_LIVE_ID,
            displayName = "ArtCNN C4F32 DS 2x",
            shortTag = "C4F32 DS",
            subtitle = "FP16 · ~5 ms/tile · Best for live reading",
            fileName = "artcnn-c4f32-ds-x2_g5_half.tflite",
            tileSize = 256,
            pad = 8,
            scale = 2,
            ioType = UpscaleIoType.FLOAT32,
        ),
        UpscaleModelSpec(
            id = "artcnn_c4f32_dn_x2_half",
            displayName = "ArtCNN C4F32 DN 2x",
            shortTag = "C4F32 DN",
            subtitle = "FP16 · ~5 ms/tile · Softer on manga screentones",
            fileName = "artcnn-c4f32-dn-x2_g5_half.tflite",
            tileSize = 256,
            pad = 8,
            scale = 2,
            ioType = UpscaleIoType.FLOAT32,
        ),
        UpscaleModelSpec(
            id = DEFAULT_DOWNLOAD_ID,
            displayName = "ArtCNN R8F64 RGB 2x",
            shortTag = "R8F64",
            subtitle = "FP16 · ~52 ms/tile · Best quality for webtoons & manga",
            fileName = "artcnn-r8f64-rgb-x2_g5_half.tflite",
            tileSize = 256,
            pad = 8,
            scale = 2,
            ioType = UpscaleIoType.FLOAT32,
        ),
        UpscaleModelSpec(
            id = LONG_STRIP_ID,
            displayName = "Real-ESRGAN AnimeVideo v3 2x",
            shortTag = "ESRGAN",
            subtitle = "FP16 · ~44 ms/tile · Stronger JPEG smoothing",
            fileName = "realesrgan-animevideov3-x2_g5_half.tflite",
            tileSize = 256,
            pad = 8,
            scale = 2,
            ioType = UpscaleIoType.FLOAT32,
            matchColor = true,
        ),
    )

    /** Former bundled test models superseded by ArtCNN R8F64 RGB; pruned on APK update. */
    val RETIRED_FILENAMES: Set<String> = setOf(
        "realesrgan-animevideov3-x2_g5_int8.tflite",
        "realcugan-pro-x2-denoise3x_g5_half.tflite",
        "realcugan-se-x2-no-denoise_g5_half.tflite",
        "span-nomosuni-x2_g5_half.tflite",
    )

    fun findById(id: String): UpscaleModelSpec? = ALL.firstOrNull { it.id == id }

    fun findByFileName(fileName: String): UpscaleModelSpec? =
        ALL.firstOrNull { it.fileName.equals(fileName, ignoreCase = true) }

    /**
     * The model a role ([roleDefault] names it) switches to once [imported] are in, from what [installed] holds
     * now; null keeps [selected], which is installed. Several imported at once each go to the role they are
     * the default of, not all to whichever came last. [AUTO_ID] is kept too: it takes what there is.
     */
    fun afterImport(selected: String, roleDefault: String, installed: Set<String>, imported: List<String>): String? =
        when {
            selected == AUTO_ID || selected in installed -> null
            roleDefault in installed -> roleDefault
            else -> imported.firstOrNull { it in installed }
        }
}
