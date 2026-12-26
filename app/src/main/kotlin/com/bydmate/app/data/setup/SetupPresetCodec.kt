package com.bydmate.app.data.setup

import com.bydmate.app.camera.BlindSpotPreferences
import com.bydmate.app.cluster.MAX_OFFSET_PCT
import com.bydmate.app.cluster.MAX_PROJECTION_PCT
import com.bydmate.app.cluster.MAX_SCALE_PCT
import com.bydmate.app.cluster.MIN_OFFSET_PCT
import com.bydmate.app.cluster.MIN_PROJECTION_PCT
import com.bydmate.app.cluster.MIN_SCALE_PCT
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.automation.RuleShareJsonLimits
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.hud.HudController
import com.bydmate.app.navdata.NavPackages
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitPreferencesImpl
import com.bydmate.app.split.SplitSide
import com.bydmate.app.ui.widget.WidgetPreferences
import com.bydmate.app.ui.widget.WidgetTheme
import com.bydmate.app.ui.widget.WidgetVisibilityMode
import com.bydmate.app.util.APP_LANGUAGES
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.VoiceLanguage
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Pure Kotlin + org.json encoder, strict validator, and preview diff engine for
 * `bydmate_setup_*.json` presets. No Android runtime dependencies.
 */
object SetupPresetCodec {
    const val FORMAT = "bydmate_setup"
    const val VERSION = 1
    const val MAX_NAME_CHARS = 80
    const val MAX_HIDE_IN_APPS = 64

    internal const val FLOAT_EPS = 1e-3f

    internal val WIDGET_APP_LIST_FIELDS: Set<SetupField> = setOf(
        SetupField.WIDGET_HIDE_IN_APPS,
        SetupField.WIDGET_SHOW_IN_APPS,
    )

    private val SECTION_BY_KEY: Map<String, SetupSection> =
        SetupSection.entries.associateBy { it.jsonKey }

    private val FIELDS_BY_SECTION: Map<SetupSection, Map<String, SetupField>> =
        SetupField.entries.groupBy { it.section }.mapValues { (_, list) -> list.associateBy { it.jsonKey } }

    // --- Export ---

    /** Pretty-printed JSON document for [preset] stamped with [appVersion]. */
    fun exportJson(preset: SetupPreset, appVersion: String): String {
        val sanitized = SetupExportSanitizer.sanitize(preset.values)
        val settingsObj = JSONObject()
        for (section in SetupSection.entries) {
            val sectionObj = JSONObject()
            SetupField.entries
                .filter { it.section == section }
                .forEach { field ->
                    sanitized[field]?.let { putJsonValue(sectionObj, field, it) }
                }
            if (sectionObj.length() > 0) settingsObj.put(section.jsonKey, sectionObj)
        }
        val rawName = preset.name.trim().take(MAX_NAME_CHARS)
        val safeName = if (RuleShareJsonLimits.accepts(rawName)) {
            rawName
        } else {
            rawName.filterNot { it in "{}[]" }.trim()
        }
        return JSONObject().apply {
            put("format", FORMAT)
            put("version", VERSION)
            put("app_version", appVersion)
            put("name", safeName)
            put("settings", settingsObj)
        }.toString(2)
    }

    // --- Parse & Validate ---

    /**
     * Parses and validates a preset file. Rejects inputs past [RuleShareJsonLimits] before
     * org.json sees them, ignores unknown sections/keys (recording them in [SetupPreset.ignoredKeys]),
     * and enforces strict types plus domain and cross-field invariants on all known keys.
     */
    fun parse(text: String): SetupPresetParseResult {
        if (!RuleShareJsonLimits.accepts(text)) return SetupPresetParseResult.Invalid
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return SetupPresetParseResult.Invalid
        if (root.opt("format") != FORMAT) return SetupPresetParseResult.Invalid
        val version = SetupFieldValidators.asStrictInt(root.opt("version")) ?: return SetupPresetParseResult.Invalid
        if (version < 1) return SetupPresetParseResult.Invalid
        if (version > VERSION) return SetupPresetParseResult.NewerVersion
        val rawName = root.opt("name")
        val name = when {
            rawName == null || rawName === JSONObject.NULL -> ""
            rawName is String -> rawName.trim().take(MAX_NAME_CHARS)
            else -> return SetupPresetParseResult.Invalid
        }
        val settings = root.opt("settings") as? JSONObject ?: return SetupPresetParseResult.Invalid
        return parseSettings(name, settings)
    }

    /** Semantic equality: float tolerance [FLOAT_EPS] and order-independent [SetupValue.StrList]. */
    fun valuesEqual(a: SetupValue?, b: SetupValue?): Boolean = when {
        a === b -> true
        a is SetupValue.FloatVal && b is SetupValue.FloatVal -> abs(a.value - b.value) < FLOAT_EPS
        a is SetupValue.StrList && b is SetupValue.StrList -> a.values.toSet() == b.values.toSet()
        else -> a == b
    }

    /**
     * Pure diff of [preset] against [current] under [env]: computes applicable changes,
     * unchanged count, environment-skipped fields, resolved split pair, and warnings.
     */
    fun preview(
        preset: SetupPreset,
        current: Map<SetupField, SetupValue>,
        env: SetupEnvironment = SetupEnvironment(),
    ): SetupPreview = SetupPreviewPlanner(preset, current, env).build()

    private fun parseSettings(name: String, settings: JSONObject): SetupPresetParseResult {
        val values = LinkedHashMap<SetupField, SetupValue>()
        val ignoredKeys = mutableListOf<String>()
        val sectionKeys = settings.keys()
        while (sectionKeys.hasNext()) {
            val sectionKey = sectionKeys.next()
            val section = SECTION_BY_KEY[sectionKey]
            if (section == null) {
                ignoredKeys.add(sectionKey)
                continue
            }
            val sectionObj = settings.opt(sectionKey) as? JSONObject ?: return SetupPresetParseResult.Invalid
            if (!parseSectionFields(section, sectionObj, values, ignoredKeys)) {
                return SetupPresetParseResult.Invalid
            }
        }
        normalizeLegacyWidgetVisibility(values)
        if (values.isEmpty() || !crossFieldValid(values)) return SetupPresetParseResult.Invalid
        return SetupPresetParseResult.Ok(SetupPreset(name = name, values = values, ignoredKeys = ignoredKeys))
    }

    private fun normalizeLegacyWidgetVisibility(values: MutableMap<SetupField, SetupValue>) {
        if (SetupField.WIDGET_VISIBILITY_MODE in values) return
        val homeOnly = (values[SetupField.WIDGET_HOME_ONLY] as? SetupValue.Bool)?.value
        val hideInApps = (values[SetupField.WIDGET_HIDE_IN_APPS] as? SetupValue.StrList)?.values
        when {
            homeOnly == true -> {
                values[SetupField.WIDGET_VISIBILITY_MODE] = SetupValue.Str(WidgetVisibilityMode.WHITELIST.key)
                if (SetupField.WIDGET_WHITELIST_HOME !in values) {
                    values[SetupField.WIDGET_WHITELIST_HOME] = SetupValue.Bool(true)
                }
                if (SetupField.WIDGET_SHOW_IN_APPS !in values) {
                    values[SetupField.WIDGET_SHOW_IN_APPS] = SetupValue.StrList(emptyList())
                }
            }
            !hideInApps.isNullOrEmpty() -> {
                values[SetupField.WIDGET_VISIBILITY_MODE] = SetupValue.Str(WidgetVisibilityMode.BLACKLIST.key)
            }
            homeOnly == false && hideInApps != null && hideInApps.isEmpty() -> {
                values[SetupField.WIDGET_VISIBILITY_MODE] = SetupValue.Str(WidgetVisibilityMode.ALL.key)
            }
        }
    }

    private fun parseSectionFields(
        section: SetupSection,
        sectionObj: JSONObject,
        values: MutableMap<SetupField, SetupValue>,
        ignoredKeys: MutableList<String>,
    ): Boolean {
        val knownFields = FIELDS_BY_SECTION.getValue(section)
        val keys = sectionObj.keys()
        while (keys.hasNext()) {
            val fieldKey = keys.next()
            val field = knownFields[fieldKey]
            if (field == null) {
                ignoredKeys.add("${section.jsonKey}.$fieldKey")
                continue
            }
            val parsed = SetupFieldValidators.parse(field, sectionObj.opt(fieldKey)) ?: return false
            values[field] = parsed
        }
        return true
    }

    private fun crossFieldValid(values: Map<SetupField, SetupValue>): Boolean {
        val currency = (values[SetupField.APP_CURRENCY] as? SetupValue.Str)?.value
        val hasCustom = SetupField.APP_CURRENCY_CUSTOM in values
        val currencyOk = when {
            currency == SettingsRepository.CUSTOM_CURRENCY_CODE && !hasCustom -> false
            hasCustom && currency != SettingsRepository.CUSTOM_CURRENCY_CODE -> false
            else -> true
        }
        val good = (values[SetupField.BATTERY_CONSUMPTION_GOOD] as? SetupValue.FloatVal)?.value
        val bad = (values[SetupField.BATTERY_CONSUMPTION_BAD] as? SetupValue.FloatVal)?.value
        val consumptionOk = good == null || bad == null || good < bad
        val bothMain = (values[SetupField.BLIND_SPOT_BOTH_ON_MAIN] as? SetupValue.Bool)?.value == true
        val bothCluster = (values[SetupField.BLIND_SPOT_BOTH_ON_CLUSTER] as? SetupValue.Bool)?.value == true
        val wide = (values[SetupField.SPLIT_WIDE_PKG] as? SetupValue.Str)?.value
        val narrow = (values[SetupField.SPLIT_NARROW_PKG] as? SetupValue.Str)?.value
        val splitOk = wide == null || narrow == null || wide != narrow
        return currencyOk && consumptionOk && !(bothMain && bothCluster) && splitOk
    }

    private fun putJsonValue(sectionObj: JSONObject, field: SetupField, value: SetupValue) {
        when (value) {
            is SetupValue.Bool -> sectionObj.put(field.jsonKey, value.value)
            is SetupValue.IntVal -> sectionObj.put(field.jsonKey, value.value)
            is SetupValue.FloatVal -> sectionObj.put(
                field.jsonKey,
                if (value.value.isFinite()) value.value.toString().toDouble() else 0.0,
            )
            is SetupValue.Str -> sectionObj.put(field.jsonKey, value.value)
            is SetupValue.StrList -> {
                val items = if (field in WIDGET_APP_LIST_FIELDS) {
                    value.values.distinct().sorted()
                } else {
                    value.values
                }
                sectionObj.put(field.jsonKey, JSONArray(items))
            }
        }
    }
}

private class SetupPreviewPlanner(
    private val preset: SetupPreset,
    private val current: Map<SetupField, SetupValue>,
    private val env: SetupEnvironment,
) {
    private val changes: MutableMap<SetupField, SetupChange> = LinkedHashMap()
    private val skipped: MutableSet<SetupField> = LinkedHashSet()
    private val warnings: MutableList<SetupWarning> = mutableListOf()
    private var unchangedCount: Int = 0
    private var resolvedSplitPair: SplitPair? = null

    fun build(): SetupPreview {
        evaluateSplitPair()
        evaluateConsumption()
        SetupField.entries
            .filter { it !in SPLIT_PAIR_FIELDS && it !in CONSUMPTION_FIELDS }
            .forEach { field ->
                preset.values[field]?.let { evaluateSingleField(field, it) }
            }
        applyBlindSpotImpliedOff()
        appendPostWarnings()
        return SetupPreview(
            preset = preset,
            applicableChanges = SetupField.entries.mapNotNull { changes[it] },
            unchangedCount = unchangedCount,
            skippedFields = skipped,
            warnings = warnings,
            resolvedSplitPair = resolvedSplitPair,
        )
    }

    private fun diff(field: SetupField, after: SetupValue): Boolean {
        val alphaTheme = preset.values.widgetAlphaTheme()
        // The snapshot holds the opacity of the selected theme only; the preset may be about another one.
        val before = if (field == SetupField.WIDGET_ALPHA && alphaTheme != current.widgetAlphaTheme()) {
            SetupValue.FloatVal(env.widgetAlphaOf(alphaTheme))
        } else {
            current[field]
        }
        if (SetupPresetCodec.valuesEqual(before, after)) {
            unchangedCount++
            return false
        }
        changes[field] = SetupChange(field, before, after)
        return true
    }

    private fun skip(field: SetupField, warning: SetupWarning) {
        skipped.add(field)
        warnings.add(warning)
    }

    private fun evaluateSplitPair() {
        val present = SPLIT_PAIR_FIELDS.filter { it in preset.values }
        if (present.isEmpty()) return
        val wide = ((preset.values[SetupField.SPLIT_WIDE_PKG] ?: current[SetupField.SPLIT_WIDE_PKG]) as? SetupValue.Str)?.value
        val narrow = ((preset.values[SetupField.SPLIT_NARROW_PKG] ?: current[SetupField.SPLIT_NARROW_PKG]) as? SetupValue.Str)?.value
        val side = ((preset.values[SetupField.SPLIT_NARROW_SIDE] ?: current[SetupField.SPLIT_NARROW_SIDE]) as? SetupValue.Str)?.value
            ?: SplitPreferencesImpl.DEFAULT_SIDE
        if (wide == null || narrow == null || wide == narrow) {
            present.forEach { skip(it, SetupWarning.IncompatibleWithCurrentState(it)) }
            return
        }
        if (!checkSplitPackagesInstalled(present, wide, narrow)) return
        val anyChanged = present.count { field -> diff(field, preset.values.getValue(field)) } > 0
        if (anyChanged) {
            val splitSide = if (side == "left") SplitSide.LEFT else SplitSide.RIGHT
            resolvedSplitPair = SplitPair(narrowPkg = narrow, widePkg = wide, narrowSide = splitSide)
        }
    }

    private fun checkSplitPackagesInstalled(present: List<SetupField>, wide: String, narrow: String): Boolean {
        val wideOk = env.isPackageInstalled(wide)
        val narrowOk = env.isPackageInstalled(narrow)
        if (wideOk && narrowOk) return true
        skipped.addAll(present)
        if (!wideOk) warnings.add(SetupWarning.MissingPackage(SetupField.SPLIT_WIDE_PKG, wide))
        if (!narrowOk) warnings.add(SetupWarning.MissingPackage(SetupField.SPLIT_NARROW_PKG, narrow))
        return false
    }

    private fun evaluateConsumption() {
        val reqGood = preset.values[SetupField.BATTERY_CONSUMPTION_GOOD] as? SetupValue.FloatVal
        val reqBad = preset.values[SetupField.BATTERY_CONSUMPTION_BAD] as? SetupValue.FloatVal
        if (reqGood == null && reqBad == null) return
        val effGood = reqGood?.value
            ?: (current[SetupField.BATTERY_CONSUMPTION_GOOD] as? SetupValue.FloatVal)?.value
            ?: SettingsRepository.DEFAULT_CONSUMPTION_GOOD.toFloat()
        val effBad = reqBad?.value
            ?: (current[SetupField.BATTERY_CONSUMPTION_BAD] as? SetupValue.FloatVal)?.value
            ?: SettingsRepository.DEFAULT_CONSUMPTION_BAD.toFloat()
        if (effGood >= effBad) {
            if (reqGood != null) {
                skip(
                    SetupField.BATTERY_CONSUMPTION_GOOD,
                    SetupWarning.IncompatibleWithCurrentState(SetupField.BATTERY_CONSUMPTION_GOOD),
                )
            }
            if (reqBad != null) {
                skip(
                    SetupField.BATTERY_CONSUMPTION_BAD,
                    SetupWarning.IncompatibleWithCurrentState(SetupField.BATTERY_CONSUMPTION_BAD),
                )
            }
            return
        }
        if (reqGood != null) diff(SetupField.BATTERY_CONSUMPTION_GOOD, reqGood)
        if (reqBad != null) diff(SetupField.BATTERY_CONSUMPTION_BAD, reqBad)
    }

    private fun evaluateSingleField(field: SetupField, requested: SetupValue) {
        if (field in SetupPresetCodec.WIDGET_APP_LIST_FIELDS) {
            val rawList = (requested as SetupValue.StrList).values.distinct().sorted()
            val (installed, missing) = rawList.partition { env.isPackageInstalled(it) }
            missing.forEach { warnings.add(SetupWarning.MissingPackage(field, it)) }
            if (rawList.isNotEmpty() && installed.isEmpty()) {
                skipped.add(field)
            } else {
                diff(field, SetupValue.StrList(installed))
            }
            return
        }
        val warning = SetupPreviewGuards.skipWarning(field, requested, env)
        if (warning != null) skip(field, warning) else diff(field, requested)
    }

    private fun applyBlindSpotImpliedOff() {
        val mainOn = preset.values[SetupField.BLIND_SPOT_BOTH_ON_MAIN] == SetupValue.Bool(true)
        val clusterOn = preset.values[SetupField.BLIND_SPOT_BOTH_ON_CLUSTER] == SetupValue.Bool(true)
        if (mainOn && SetupField.BLIND_SPOT_BOTH_ON_CLUSTER !in preset.values &&
            current[SetupField.BLIND_SPOT_BOTH_ON_CLUSTER] == SetupValue.Bool(true)
        ) {
            changes[SetupField.BLIND_SPOT_BOTH_ON_CLUSTER] =
                SetupChange(SetupField.BLIND_SPOT_BOTH_ON_CLUSTER, SetupValue.Bool(true), SetupValue.Bool(false))
        }
        if (clusterOn && SetupField.BLIND_SPOT_BOTH_ON_MAIN !in preset.values &&
            current[SetupField.BLIND_SPOT_BOTH_ON_MAIN] == SetupValue.Bool(true)
        ) {
            changes[SetupField.BLIND_SPOT_BOTH_ON_MAIN] =
                SetupChange(SetupField.BLIND_SPOT_BOTH_ON_MAIN, SetupValue.Bool(true), SetupValue.Bool(false))
        }
    }

    private fun appendPostWarnings() {
        if (needsRebootWarning()) {
            warnings.add(SetupWarning.RebootMayBeRequired)
        }
        val voiceLangChange = changes[SetupField.ASSISTANT_VOICE_LANGUAGE]
        if (voiceLangChange != null) {
            val code = (voiceLangChange.after as SetupValue.Str).value
            val toggles = env.voiceLanguageTogglesAgent(code)
            val switches = env.voiceLanguageSwitchesVoice(code)
            if (toggles || switches) {
                warnings.add(SetupWarning.VoiceLanguageSideEffects(code, toggles, switches))
            }
        }
        if (preset.ignoredKeys.isNotEmpty()) {
            warnings.add(SetupWarning.IgnoredUnknownKeys(preset.ignoredKeys))
        }
    }

    private fun needsRebootWarning(): Boolean {
        val enablesDirect = changes[SetupField.CLUSTER_DIRECT_PROJECTION]?.after == SetupValue.Bool(true)
        if (enablesDirect) return true
        if (env.platformizedSplitFirmware) return false
        val effectiveMirror = ((changes[SetupField.CLUSTER_MIRROR_ENABLED]?.after
            ?: current[SetupField.CLUSTER_MIRROR_ENABLED]) as? SetupValue.Bool)?.value == true
        val effectiveDirect = env.directProjectionForced ||
            ((changes[SetupField.CLUSTER_DIRECT_PROJECTION]?.after
                ?: current[SetupField.CLUSTER_DIRECT_PROJECTION]) as? SetupValue.Bool)?.value == true
        if (effectiveMirror && effectiveDirect) return false
        val wasFreeformSplit = current[SetupField.SPLIT_ENABLED] == SetupValue.Bool(true) &&
            current[SetupField.SPLIT_NATIVE_MODE] != SetupValue.Bool(true)
        val effectiveSplitEnabled = ((changes[SetupField.SPLIT_ENABLED]?.after
            ?: current[SetupField.SPLIT_ENABLED]) as? SetupValue.Bool)?.value == true
        val effectiveNative = ((changes[SetupField.SPLIT_NATIVE_MODE]?.after
            ?: current[SetupField.SPLIT_NATIVE_MODE]) as? SetupValue.Bool)?.value == true
        val nowFreeformSplit = effectiveSplitEnabled && !effectiveNative
        return !wasFreeformSplit && nowFreeformSplit
    }

    companion object {
        private val SPLIT_PAIR_FIELDS = listOf(
            SetupField.SPLIT_WIDE_PKG,
            SetupField.SPLIT_NARROW_PKG,
            SetupField.SPLIT_NARROW_SIDE,
        )

        private val CONSUMPTION_FIELDS = setOf(
            SetupField.BATTERY_CONSUMPTION_GOOD,
            SetupField.BATTERY_CONSUMPTION_BAD,
        )
    }
}

private object SetupExportSanitizer {
    fun sanitize(values: Map<SetupField, SetupValue>): Map<SetupField, SetupValue> {
        val out = LinkedHashMap<SetupField, SetupValue>()
        for (field in SetupField.entries) {
            val raw = values[field] ?: continue
            if (field in SetupPresetCodec.WIDGET_APP_LIST_FIELDS) {
                if (raw is SetupValue.StrList) {
                    val cleaned = raw.values
                        .filter { SetupFieldValidators.PACKAGE_REGEX.matches(it) }
                        .distinct()
                        .sorted()
                        .take(SetupPresetCodec.MAX_HIDE_IN_APPS)
                    out[field] = SetupValue.StrList(cleaned)
                }
            } else {
                SetupFieldValidators.parse(field, toJsonRaw(raw))?.let { out[field] = it }
            }
        }
        sanitizeConsumptionAndCurrency(values, out)
        sanitizeSplitAndBlindSpot(out)
        return out
    }

    private fun sanitizeConsumptionAndCurrency(
        rawValues: Map<SetupField, SetupValue>,
        out: MutableMap<SetupField, SetupValue>,
    ) {
        val good = (out[SetupField.BATTERY_CONSUMPTION_GOOD] as? SetupValue.FloatVal)?.value
        val bad = (out[SetupField.BATTERY_CONSUMPTION_BAD] as? SetupValue.FloatVal)?.value
        val invalidGood = SetupField.BATTERY_CONSUMPTION_GOOD in rawValues && good == null
        val invalidBad = SetupField.BATTERY_CONSUMPTION_BAD in rawValues && bad == null
        val inverted = good != null && bad != null && good >= bad
        if (invalidGood || invalidBad || inverted) {
            out.remove(SetupField.BATTERY_CONSUMPTION_GOOD)
            out.remove(SetupField.BATTERY_CONSUMPTION_BAD)
        }
        val currency = (out[SetupField.APP_CURRENCY] as? SetupValue.Str)?.value
        if (currency == SettingsRepository.CUSTOM_CURRENCY_CODE) {
            if (SetupField.APP_CURRENCY_CUSTOM !in out) out.remove(SetupField.APP_CURRENCY)
        } else {
            out.remove(SetupField.APP_CURRENCY_CUSTOM)
        }
    }

    private fun sanitizeSplitAndBlindSpot(out: MutableMap<SetupField, SetupValue>) {
        val wide = (out[SetupField.SPLIT_WIDE_PKG] as? SetupValue.Str)?.value
        val narrow = (out[SetupField.SPLIT_NARROW_PKG] as? SetupValue.Str)?.value
        if (wide != null && narrow != null && wide == narrow) {
            out.remove(SetupField.SPLIT_WIDE_PKG)
            out.remove(SetupField.SPLIT_NARROW_PKG)
        }
        val bothMain = (out[SetupField.BLIND_SPOT_BOTH_ON_MAIN] as? SetupValue.Bool)?.value == true
        val bothCluster = (out[SetupField.BLIND_SPOT_BOTH_ON_CLUSTER] as? SetupValue.Bool)?.value == true
        if (bothMain && bothCluster) {
            out.remove(SetupField.BLIND_SPOT_BOTH_ON_MAIN)
            out.remove(SetupField.BLIND_SPOT_BOTH_ON_CLUSTER)
        }
    }

    private fun toJsonRaw(value: SetupValue): Any = when (value) {
        is SetupValue.Bool -> value.value
        is SetupValue.IntVal -> value.value
        is SetupValue.FloatVal -> if (value.value.isFinite()) value.value.toString().toDouble() else Double.NaN
        is SetupValue.Str -> value.value
        is SetupValue.StrList -> JSONArray(value.values)
    }
}

private object SetupPreviewGuards {
    fun skipWarning(field: SetupField, requested: SetupValue, env: SetupEnvironment): SetupWarning? = when (field) {
        SetupField.WIDGET_LEFT_TAP_APP_PKG, SetupField.CLUSTER_TARGET_PACKAGE -> {
            val pkg = (requested as SetupValue.Str).value
            if (!env.isPackageInstalled(pkg)) SetupWarning.MissingPackage(field, pkg) else null
        }
        SetupField.SYSTEM_ROUTE_NAVIGATOR -> routeNavigatorWarning((requested as SetupValue.Str).value, env)
        SetupField.WIDGET_ENABLED,
        SetupField.BLIND_SPOT_ENABLED,
        SetupField.SYSTEM_ADB_RESTORE_ENABLED,
        SetupField.CLUSTER_DIRECT_PROJECTION,
        -> capabilityWarning(field, requested, env)
        else -> null
    }

    private fun routeNavigatorWarning(nav: String, env: SetupEnvironment): SetupWarning? = when (nav) {
        RouteNavigatorUris.MAPS ->
            if (NavPackages.YANDEX_MAPS.any { env.isPackageInstalled(it) }) null
            else SetupWarning.MissingPackage(SetupField.SYSTEM_ROUTE_NAVIGATOR, NavPackages.YANDEX_MAPS.first())
        RouteNavigatorUris.YANDEX ->
            if (NavPackages.YANDEX_NAVI.any { env.isPackageInstalled(it) }) null
            else SetupWarning.MissingPackage(SetupField.SYSTEM_ROUTE_NAVIGATOR, RouteNavigatorUris.YANDEX_PACKAGE)
        else -> {
            // Maps.me ships under two packages (pro first, legacy second); any of them counts.
            if (RouteNavigatorUris.packagesOf(nav).any { env.isPackageInstalled(it) }) null
            else SetupWarning.MissingPackage(SetupField.SYSTEM_ROUTE_NAVIGATOR, RouteNavigatorUris.packageOf(nav))
        }
    }

    private fun capabilityWarning(field: SetupField, requested: SetupValue, env: SetupEnvironment): SetupWarning? {
        val enabling = requested == SetupValue.Bool(true)
        return when (field) {
            SetupField.WIDGET_ENABLED ->
                if (enabling && !env.canDrawOverlays) SetupWarning.OverlayPermissionRequired else null
            SetupField.BLIND_SPOT_ENABLED ->
                if (enabling && (!env.hasCameraPermission || !env.canDrawOverlays)) {
                    SetupWarning.BlindSpotPermissionRequired
                } else {
                    null
                }
            SetupField.SYSTEM_ADB_RESTORE_ENABLED ->
                if (enabling && !env.adbRestoreSupported) SetupWarning.AdbRestoreUnsupported else null
            SetupField.CLUSTER_DIRECT_PROJECTION ->
                if (env.directProjectionForced) SetupWarning.DirectProjectionForced else null
            else -> null
        }
    }
}

private object SetupFieldValidators {
    private const val CONSUMPTION_GOOD_MIN = 5.0f
    private const val CONSUMPTION_GOOD_MAX = 60.0f
    private const val CONSUMPTION_BAD_MIN = 5.0f
    private const val CONSUMPTION_BAD_MAX = 80.0f
    private const val WIDGET_ALPHA_MIN = 0.3f
    private const val WIDGET_ALPHA_MAX = 1.0f
    private const val TTS_RATE_MIN = 0.7f
    private const val TTS_RATE_MAX = 1.4f
    private const val TTS_LIVELINESS_MIN = 0
    private const val TTS_LIVELINESS_MAX = 100

    val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    private val boolParser: (Any?) -> SetupValue? = { (it as? Boolean)?.let(SetupValue::Bool) }
    private val pkgParser: (Any?) -> SetupValue? = { raw ->
        (raw as? String)?.takeIf { PACKAGE_REGEX.matches(it) }?.let(SetupValue::Str)
    }

    private val parsers: Map<SetupField, (Any?) -> SetupValue?> =
        appAndBatteryParsers() + widgetAndClusterParsers() + vehicleAndAssistantParsers()

    fun parse(field: SetupField, raw: Any?): SetupValue? = parsers.getValue(field)(raw)

    fun asStrictInt(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is Long -> raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        else -> null
    }

    private fun asStrictFloat(raw: Any?): Float? = when (raw) {
        is Float -> raw.takeIf { it.isFinite() }
        is Double -> raw.toFloat().takeIf { it.isFinite() }
        is Int -> raw.toFloat()
        is Long -> raw.toFloat()
        is Number -> raw.toFloat().takeIf { it.isFinite() }
        else -> null
    }

    private fun strIn(allowed: Set<String>): (Any?) -> SetupValue? = { raw ->
        (raw as? String)?.takeIf { it in allowed }?.let(SetupValue::Str)
    }

    private fun intIn(range: IntRange): (Any?) -> SetupValue? = { raw ->
        asStrictInt(raw)?.takeIf { it in range }?.let(SetupValue::IntVal)
    }

    private fun floatIn(min: Float, max: Float): (Any?) -> SetupValue? = { raw ->
        asStrictFloat(raw)?.takeIf { it in min..max }?.let(SetupValue::FloatVal)
    }

    private fun parseHideInApps(raw: Any?): SetupValue? {
        val arr = raw as? JSONArray ?: return null
        if (arr.length() > SetupPresetCodec.MAX_HIDE_IN_APPS) return null
        val items = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.opt(i) as? String ?: return null
            if (!PACKAGE_REGEX.matches(item)) return null
            items.add(item)
        }
        return SetupValue.StrList(items.distinct().sorted())
    }

    private fun appAndBatteryParsers(): Map<SetupField, (Any?) -> SetupValue?> {
        val appLanguages = APP_LANGUAGES.map { it.first }.toSet()
        val currencies = SettingsRepository.CURRENCIES.map { it.code }.toSet() + SettingsRepository.CUSTOM_CURRENCY_CODE
        val connectors = ChargeConnector.entries.map { it.key }.toSet()
        val fontScale: (Any?) -> SetupValue? = { raw ->
            asStrictFloat(raw)?.let { v ->
                LocalePreferences.FONT_SCALES.firstOrNull { abs(it - v) < SetupPresetCodec.FLOAT_EPS }
                    ?.let(SetupValue::FloatVal)
            }
        }
        val customCurrency: (Any?) -> SetupValue? = { raw ->
            (raw as? String)?.trim()
                ?.takeIf { it.length in 1..SettingsRepository.CUSTOM_CURRENCY_MAX_CHARS }
                ?.let(SetupValue::Str)
        }
        return mapOf(
            SetupField.APP_LANGUAGE to strIn(appLanguages),
            SetupField.APP_FONT_SCALE to fontScale,
            SetupField.APP_UNITS to strIn(setOf("km", "miles")),
            SetupField.APP_PRESSURE_UNIT to strIn(setOf("bar", "psi")),
            SetupField.APP_CURRENCY to strIn(currencies),
            SetupField.APP_CURRENCY_CUSTOM to customCurrency,
            SetupField.APP_MAP_TILE_SOURCE to strIn(setOf("osm", "amap")),
            SetupField.APP_AUTO_CHECK_UPDATES to boolParser,
            SetupField.APP_QUIET_NOTIFICATION to boolParser,
            SetupField.BATTERY_CHARGE_CONNECTOR to strIn(connectors),
            SetupField.BATTERY_CONSUMPTION_GOOD to floatIn(CONSUMPTION_GOOD_MIN, CONSUMPTION_GOOD_MAX),
            SetupField.BATTERY_CONSUMPTION_BAD to floatIn(CONSUMPTION_BAD_MIN, CONSUMPTION_BAD_MAX),
            SetupField.BATTERY_RANGE_CALC_METHOD to strIn(setOf("auto", "manual")),
        )
    }

    private fun widgetAndClusterParsers(): Map<SetupField, (Any?) -> SetupValue?> = mapOf(
        SetupField.WIDGET_ENABLED to boolParser,
        SetupField.WIDGET_ALPHA to floatIn(WIDGET_ALPHA_MIN, WIDGET_ALPHA_MAX),
        SetupField.WIDGET_SCALE to floatIn(WidgetPreferences.SCALE_MIN, WidgetPreferences.SCALE_MAX),
        SetupField.WIDGET_HIDE_ON_YOUTUBE to boolParser,
        SetupField.WIDGET_HOME_ONLY to boolParser,
        SetupField.WIDGET_HIDE_IN_APPS to ::parseHideInApps,
        SetupField.WIDGET_LEFT_TAP_ZONING to boolParser,
        SetupField.WIDGET_LEFT_TAP_MODE to strIn(setOf("APP", "SPLIT")),
        SetupField.WIDGET_LEFT_TAP_APP_PKG to pkgParser,
        SetupField.WIDGET_BUTTONS_ENABLED to boolParser,
        SetupField.WIDGET_VISIBILITY_MODE to { raw ->
            (raw as? String)?.takeIf { WidgetVisibilityMode.fromKey(it) != null }?.let(SetupValue::Str)
        },
        SetupField.WIDGET_SHOW_IN_APPS to ::parseHideInApps,
        SetupField.WIDGET_WHITELIST_HOME to boolParser,
        SetupField.WIDGET_THEME to strIn(WidgetTheme.entries.map { it.key }.toSet()),
        SetupField.CLUSTER_MIRROR_ENABLED to boolParser,
        SetupField.CLUSTER_DIRECT_PROJECTION to boolParser,
        SetupField.CLUSTER_AUTO_CONTAINER to boolParser,
        SetupField.CLUSTER_PREFER_FULL_DISPLAY to boolParser,
        SetupField.CLUSTER_MUSIC_CARD to boolParser,
        SetupField.CLUSTER_TARGET_PACKAGE to pkgParser,
        SetupField.CLUSTER_WIDTH_PCT to intIn(MIN_PROJECTION_PCT..MAX_PROJECTION_PCT),
        SetupField.CLUSTER_HEIGHT_PCT to intIn(MIN_PROJECTION_PCT..MAX_PROJECTION_PCT),
        SetupField.CLUSTER_OFFSET_X_PCT to intIn(MIN_OFFSET_PCT..MAX_OFFSET_PCT),
        SetupField.CLUSTER_OFFSET_Y_PCT to intIn(MIN_OFFSET_PCT..MAX_OFFSET_PCT),
        SetupField.CLUSTER_SCALE_PCT to intIn(MIN_SCALE_PCT..MAX_SCALE_PCT),
    )

    private fun vehicleAndAssistantParsers(): Map<SetupField, (Any?) -> SetupValue?> {
        val navigators = setOf(
            RouteNavigatorUris.YANDEX,
            RouteNavigatorUris.DGIS,
            RouteNavigatorUris.MAPS,
            RouteNavigatorUris.WAZE,
            RouteNavigatorUris.MAPSME,
        )
        val voiceLanguages = VoiceLanguage.entries.map { it.code }.toSet()
        val personas = AgentPersona.entries.map { it.id }.toSet()
        return mapOf(
            SetupField.HUD_ENABLED to boolParser,
            SetupField.HUD_SPEED_SIGN to boolParser,
            SetupField.HUD_MODE to intIn(HudController.MODE_GLASS_ONLY..HudController.MODE_LMCN),
            SetupField.BLIND_SPOT_ENABLED to boolParser,
            SetupField.BLIND_SPOT_THRESHOLD_KMH to intIn(
                BlindSpotPreferences.MIN_THRESHOLD_KMH..BlindSpotPreferences.MAX_THRESHOLD_KMH,
            ),
            SetupField.BLIND_SPOT_PIP_WIDTH_PCT to intIn(
                BlindSpotPreferences.MIN_PIP_WIDTH_PCT..BlindSpotPreferences.MAX_PIP_WIDTH_PCT,
            ),
            SetupField.BLIND_SPOT_MAX_SHOW_SEC to intIn(
                BlindSpotPreferences.MIN_MAX_SHOW_SEC..BlindSpotPreferences.MAX_MAX_SHOW_SEC,
            ),
            SetupField.BLIND_SPOT_BSD_GLOW to boolParser,
            SetupField.BLIND_SPOT_BOTH_ON_MAIN to boolParser,
            SetupField.BLIND_SPOT_BOTH_ON_CLUSTER to boolParser,
            SetupField.BLIND_SPOT_PIP_ROTATE_90 to boolParser,
            SetupField.SPLIT_ENABLED to boolParser,
            SetupField.SPLIT_NATIVE_MODE to boolParser,
            SetupField.SPLIT_WIDE_PKG to pkgParser,
            SetupField.SPLIT_NARROW_PKG to pkgParser,
            SetupField.SPLIT_NARROW_SIDE to strIn(setOf("left", "right")),
            SetupField.SYSTEM_KNOB_PLAY_PAUSE to boolParser,
            SetupField.SYSTEM_ADB_RESTORE_ENABLED to boolParser,
            SetupField.SYSTEM_ROUTE_NAVIGATOR to strIn(navigators),
            SetupField.ASSISTANT_VOICE_LANGUAGE to strIn(voiceLanguages),
            SetupField.ASSISTANT_AGENT_GENDER to strIn(setOf("m", "f")),
            SetupField.ASSISTANT_AGENT_PERSONA to strIn(personas),
            SetupField.ASSISTANT_CLOSE_AFTER_COMMAND to boolParser,
            SetupField.ASSISTANT_TTS_ENABLED to boolParser,
            SetupField.ASSISTANT_TTS_RATE to floatIn(TTS_RATE_MIN, TTS_RATE_MAX),
            SetupField.ASSISTANT_TTS_LIVELINESS to intIn(TTS_LIVELINESS_MIN..TTS_LIVELINESS_MAX),
        )
    }
}
