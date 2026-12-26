package com.bydmate.app.data.car

import androidx.annotation.DrawableRes
import com.bydmate.app.R

/**
 * Monochrome 3/4 car silhouette presets bundled for the dashboard hero background.
 */
enum class CarPresetId(
    val key: String,
    @DrawableRes val drawableRes: Int,
    val displayName: String,
) {
    LEOPARD_3("leopard3", R.drawable.car_preset_leopard3, "Leopard 3"),
    LEOPARD_5("leopard5", R.drawable.car_preset_leopard5, "Leopard 5"),
    LEOPARD_8("leopard8", R.drawable.car_preset_leopard8, "Leopard 8"),
    SONG_PLUS("song_plus", R.drawable.car_preset_song_plus, "Song Plus"),
    SONG_L("song_l", R.drawable.car_preset_song_l, "Song L"),
    SONG_PRO("song_pro", R.drawable.car_preset_song_pro, "Song Pro"),
    YUAN_PLUS("yuan_plus", R.drawable.car_preset_yuan_plus, "Yuan Plus / Atto 3"),
    YUAN_UP("yuan_up", R.drawable.car_preset_yuan_up, "Yuan Up"),
    TANG("tang", R.drawable.car_preset_tang, "Tang"),
    HAN("han", R.drawable.car_preset_han, "Han"),
    QIN_PLUS("qin_plus", R.drawable.car_preset_qin_plus, "Qin Plus"),
    DOLPHIN("dolphin", R.drawable.car_preset_dolphin, "Dolphin"),
    SEAL("seal", R.drawable.car_preset_seal, "Seal"),
    SEAL_06_GT("seal_06_gt", R.drawable.car_preset_seal_06_gt, "Seal 06 GT"),
    SEALION_07("sealion07", R.drawable.car_preset_sealion07, "Sealion 07"),
    SEAGULL("seagull", R.drawable.car_preset_seagull, "Seagull"),
    DENZA_D9("denza_d9", R.drawable.car_preset_denza_d9, "Denza D9"),
    DENZA_Z9GT("denza_z9gt", R.drawable.car_preset_denza_z9gt, "Denza Z9GT"),
    DENZA_N9("denza_n9", R.drawable.car_preset_denza_n9, "Denza N9"),
    GENERIC_SUV("generic_suv", R.drawable.car_preset_generic_suv, "Generic SUV"),
    ;

    companion object {
        fun fromKey(key: String?): CarPresetId? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Dashboard background selection mode stored in [com.bydmate.app.data.local.LocalePreferences].
 */
enum class DashboardBgMode(val key: String) {
    AUTO("auto"),
    PRESET("preset"),
    CUSTOM_PHOTO("custom_photo"),
    NONE("none"),
    ;

    companion object {
        fun fromKey(key: String?): DashboardBgMode = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/**
 * Maps known BYD AutoType codes (from `assets/dtc/models.tsv` and confirmed fleet logs) to
 * [CarPresetId]. Models without a dedicated silhouette (such as Sea Lion 05 EV `213` and
 * Denza N7 `152`) are intentionally omitted so they fall back to [CarPresetId.GENERIC_SUV].
 */
object CarVisualCatalog {

    private val autoTypeToPreset: Map<Int, CarPresetId> = buildMap {
        fun bind(preset: CarPresetId, vararg codes: Int) {
            for (code in codes) put(code, preset)
        }

        bind(CarPresetId.LEOPARD_3, 164, 259, 260, 261, 262, 357)
        bind(CarPresetId.LEOPARD_5, 153, 222, 237, 304, 376)
        bind(CarPresetId.LEOPARD_8, 155, 279, 313, 340, 381, 447)
        bind(CarPresetId.SONG_PLUS, 162, 173, 243, 330)
        bind(CarPresetId.SONG_L, 265)
        bind(CarPresetId.YUAN_PLUS, 91)
        bind(CarPresetId.YUAN_UP, 345, 418)
        bind(
            CarPresetId.TANG,
            52, 125, 126, 156, 157, 195, 202, 203, 209, 223, 224, 228, 236, 354, 355, 356,
        )
        bind(CarPresetId.HAN, 121, 135, 176, 177, 210, 263, 264)
        bind(CarPresetId.DOLPHIN, 127, 218)
        bind(CarPresetId.SEAL, 138, 216)
        bind(CarPresetId.SEALION_07, 182, 205, 207, 286)
        bind(CarPresetId.DENZA_D9, 56, 57, 60, 107, 180, 221, 257, 258, 300, 408)
        bind(CarPresetId.DENZA_Z9GT, 170, 171, 211, 212, 229)
    }

    /** Returns the preset for [autoType], or [CarPresetId.GENERIC_SUV] when unknown or null. */
    fun presetForAutoType(autoType: Int?): CarPresetId =
        autoType?.let(autoTypeToPreset::get) ?: CarPresetId.GENERIC_SUV

    /** Returns the model label for a mapped [autoType], or null when unknown or sentinel. */
    fun modelLabelForAutoType(autoType: Int?): String? =
        autoType?.let(autoTypeToPreset::get)?.displayName

    /** Returns all AutoType codes explicitly mapped to a model preset. */
    fun allMappedAutoTypes(): Set<Int> = autoTypeToPreset.keys
}

/**
 * Concrete visual resolved from [DashboardBgState] for rendering on the dashboard.
 */
sealed interface ResolvedDashboardBg {
    data class Preset(val preset: CarPresetId) : ResolvedDashboardBg
    data class CustomPhoto(val path: String, val revision: Long) : ResolvedDashboardBg
    data object None : ResolvedDashboardBg
}

/**
 * Persisted and runtime inputs that determine the dashboard hero background.
 */
data class DashboardBgState(
    val mode: DashboardBgMode = DashboardBgMode.AUTO,
    val manualPreset: CarPresetId? = null,
    val detectedAutoType: Int? = null,
    val customPhotoPath: String? = null,
    val customPhotoRevision: Long = 0L,
) {
    fun resolvedVisual(): ResolvedDashboardBg = when (mode) {
        DashboardBgMode.NONE -> ResolvedDashboardBg.None
        DashboardBgMode.AUTO -> ResolvedDashboardBg.Preset(
            CarVisualCatalog.presetForAutoType(detectedAutoType),
        )
        DashboardBgMode.PRESET -> ResolvedDashboardBg.Preset(
            manualPreset ?: CarVisualCatalog.presetForAutoType(detectedAutoType),
        )
        DashboardBgMode.CUSTOM_PHOTO -> {
            val path = customPhotoPath?.takeIf { it.isNotBlank() }
            if (path != null) {
                ResolvedDashboardBg.CustomPhoto(path, customPhotoRevision)
            } else {
                ResolvedDashboardBg.Preset(CarVisualCatalog.presetForAutoType(detectedAutoType))
            }
        }
    }
}
