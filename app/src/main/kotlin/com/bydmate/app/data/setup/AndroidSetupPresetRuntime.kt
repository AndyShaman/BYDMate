package com.bydmate.app.data.setup

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.bydmate.app.camera.BlindSpotPreferences
import com.bydmate.app.cluster.CENTER_OFFSET_PCT
import com.bydmate.app.cluster.ClusterProjectionManager
import com.bydmate.app.cluster.DEFAULT_SCALE_PCT
import com.bydmate.app.cluster.MAX_PROJECTION_PCT
import com.bydmate.app.cluster.NAVI_PACKAGE
import com.bydmate.app.data.autoservice.AdbRestoreManager
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.parseNumericSetting
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.hud.HudController
import com.bydmate.app.service.TrackingService
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.split.Split37Engine
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitPreferences
import com.bydmate.app.ui.widget.LeftTapMode
import com.bydmate.app.ui.widget.WidgetController
import com.bydmate.app.ui.widget.WidgetPreferences
import com.bydmate.app.ui.widget.WidgetTheme
import com.bydmate.app.ui.widget.WidgetVisibilityMode
import com.bydmate.app.util.applyAppLanguage as applyRuntimeAppLanguage
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.TtsModelManager
import com.bydmate.app.voice.TtsVoice
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.TtsVoiceEngine
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import com.bydmate.app.voice.online.effectiveTtsSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Android production implementation of [SetupPresetRuntime], bridging preset snapshot/preview/apply
 * to Room, SharedPreferences, and the live controllers (widget, cluster, HUD, blind spot, split,
 * ADB restore, and TTS).
 */
@Suppress("TooManyFunctions", "LongParameterList") // mirrors SetupPresetRuntime and wires its Android collaborators
class AndroidSetupPresetRuntime(
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val localePreferences: LocalePreferences,
    private val hudController: HudController,
    private val splitPreferences: SplitPreferences,
    private val adbRestoreManager: AdbRestoreManager,
    private val helperClient: HelperClient,
    private val helperBootstrap: HelperBootstrap,
    private val ttsEngine: TtsEngine,
    private val widgetPreferences: WidgetPreferences = WidgetPreferences(context.applicationContext),
    private val blindSpotPreferences: BlindSpotPreferences = BlindSpotPreferences(context.applicationContext),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val readyTtsVoicesProvider: (() -> Set<String>)? = null,
    private val onAppLanguageChanged: (String) -> Unit = {},
    private val onFontScaleChanged: (Float) -> Unit = {},
    private val onVoiceLanguageChanged: (suspend (String) -> Unit)? = null,
    private val onAgentGenderChanged: ((String) -> Unit)? = null,
) : SetupPresetRuntime {

    private val appContext: Context = context.applicationContext
    private val clusterPrefs: SharedPreferences
        get() = appContext.getSharedPreferences(ClusterProjectionManager.PREFS_NAME, Context.MODE_PRIVATE)
    private val blindSpotRawPrefs: SharedPreferences
        get() = appContext.getSharedPreferences(BlindSpotPreferences.PREFS_NAME, Context.MODE_PRIVATE)
    private val voicePrefs: SharedPreferences
        get() = appContext.getSharedPreferences(RouteNavigatorUris.PREFS_NAME, Context.MODE_PRIVATE)

    // Populated during readSnapshot() so non-suspend readEnvironment() reflects Room accurately.
    @Volatile private var cachedAgentEnabled: Boolean = false
    @Volatile private var cachedHasOpenRouterKey: Boolean = false

    override suspend fun readSnapshot(): Map<SetupField, SetupValue> {
        cachedAgentEnabled = settingsRepository.isAgentEnabled()
        cachedHasOpenRouterKey = settingsRepository.getString(SettingsRepository.KEY_OPENROUTER_API_KEY, "").isNotBlank()
        return buildMap {
            readAppAndBatterySnapshot(this)
            readWidgetSnapshot(this)
            readClusterAndHudSnapshot(this)
            readBlindSpotAndSplitSnapshot(this)
            readSystemAndAssistantSnapshot(this)
        }
    }

    override fun readEnvironment(): SetupEnvironment {
        val voice = voicePrefs
        val agentEnabled = cachedAgentEnabled
        val hasOpenRouterKey = cachedHasOpenRouterKey
        val agentOnForLanguage = voice.getBoolean(PREF_AGENT_ON_FOR_LANGUAGE, false)
        val currentLang = VoiceLanguage.fromCode(voice.getString(VoiceLanguage.PREF_KEY, null))
        val gender = if (voice.getString(SetupPresetApplier.KEY_AGENT_GENDER, DEFAULT_GENDER) == "f") {
            TtsGender.FEMALE
        } else {
            TtsGender.MALE
        }
        val currentVoiceId = voice.getString(KEY_TTS_VOICE, TtsModelManager.DEFAULT_VOICE_ID)
            ?: TtsModelManager.DEFAULT_VOICE_ID
        val rawSource = voice.getString(KEY_TTS_SOURCE, TtsRouter.OFFLINE) ?: TtsRouter.OFFLINE
        val currentSource = if (rawSource == LEGACY_OPENAI_SOURCE) TtsRouter.OFFLINE else rawSource
        val readyVoices = readyTtsVoicesProvider?.invoke() ?: scanReadyTtsVoices(appContext)

        return SetupEnvironment(
            isPackageInstalled = { pkg -> appContext.packageManager.getLaunchIntentForPackage(pkg) != null },
            canDrawOverlays = Settings.canDrawOverlays(appContext),
            hasCameraPermission = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.CAMERA,
            ) == PackageManager.PERMISSION_GRANTED,
            adbRestoreSupported = adbRestoreManager.isSupported(),
            directProjectionForced = ClusterProjectionManager.isDirectForced(appContext),
            platformizedSplitFirmware = Split37Engine.isPlatformizedFirmware(),
            voiceLanguageTogglesAgent = { code ->
                shouldWarnAgentToggle(
                    currentLang = currentLang,
                    targetLang = VoiceLanguage.fromCode(code),
                    agentEnabled = agentEnabled,
                    agentOnForLanguage = agentOnForLanguage,
                )
            },
            voiceLanguageSwitchesVoice = { code ->
                willSwitchVoiceForLanguage(
                    target = VoiceLanguage.fromCode(code),
                    gender = gender,
                    currentVoiceId = currentVoiceId,
                    currentSource = currentSource,
                    readyVoices = readyVoices,
                    hasOpenRouterKey = hasOpenRouterKey,
                )
            },
        )
    }

    override suspend fun writeRoomSettings(values: Map<String, String>) {
        settingsRepository.setStrings(values)
    }

    override suspend fun applyAppLanguage(lang: String) = withContext(mainDispatcher) {
        applyRuntimeAppLanguage(appContext, localePreferences, lang)
        onAppLanguageChanged(lang)
    }

    override fun applyFontScale(scale: Float) {
        localePreferences.setFontScale(scale)
        onFontScaleChanged(scale)
    }

    override fun applyAutoCheckUpdates(enabled: Boolean) {
        UpdateChecker.setAutoCheckEnabled(appContext, enabled)
    }

    override fun writeClusterPrefs(mutations: Map<String, Any>) {
        writeSharedPrefs(clusterPrefs, mutations)
    }

    override fun resolveAppLabel(pkg: String): String = runCatching {
        val pm = appContext.packageManager
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
    }.getOrDefault(pkg)

    override fun setClusterMirrorEnabled(enabled: Boolean) {
        ClusterProjectionManager.setMirrorEnabled(appContext, enabled, helperClient, helperBootstrap)
    }

    override fun setClusterDirectProjectionEnabled(enabled: Boolean) {
        ClusterProjectionManager.setDirectProjectionEnabled(appContext, enabled, helperClient, helperBootstrap)
    }

    override fun reprojectCluster() {
        ClusterProjectionManager.reproject(appContext, helperClient, helperBootstrap)
    }

    override fun enableStarControl() {
        ClusterProjectionManager.enableStarControl(helperClient, helperBootstrap)
    }

    override fun writeWidgetPrefs(mutations: Map<SetupField, SetupValue>, leftTapLabel: String?) {
        // Theme first: the opacity is stored for the theme that is current when it is written.
        for ((field, value) in mutations.entries.sortedByDescending { it.key == SetupField.WIDGET_THEME }) {
            writeWidgetField(field, value, leftTapLabel)
        }
    }

    private fun writeWidgetField(field: SetupField, value: SetupValue, leftTapLabel: String?) {
        when (field) {
            SetupField.WIDGET_ALPHA -> widgetPreferences.setAlpha((value as SetupValue.FloatVal).value)
            SetupField.WIDGET_SCALE -> widgetPreferences.setScale((value as SetupValue.FloatVal).value)
            SetupField.WIDGET_THEME ->
                WidgetTheme.fromKey((value as SetupValue.Str).value)?.let { widgetPreferences.setTheme(it) }
            SetupField.WIDGET_LEFT_TAP_ZONING ->
                widgetPreferences.setLeftTapZoningEnabled((value as SetupValue.Bool).value)
            SetupField.WIDGET_LEFT_TAP_MODE ->
                widgetPreferences.setLeftTapMode(LeftTapMode.valueOf((value as SetupValue.Str).value))
            SetupField.WIDGET_LEFT_TAP_APP_PKG -> {
                val pkg = (value as SetupValue.Str).value
                widgetPreferences.setLeftTapApp(pkg, leftTapLabel ?: resolveAppLabel(pkg))
            }
            SetupField.WIDGET_BUTTONS_ENABLED ->
                widgetPreferences.setButtonsEnabled((value as SetupValue.Bool).value)
            else -> writeWidgetVisibilityField(field, value)
        }
    }

    private fun writeWidgetVisibilityField(field: SetupField, value: SetupValue) {
        when (field) {
            SetupField.WIDGET_HIDE_ON_YOUTUBE -> widgetPreferences.setHideOnYoutube((value as SetupValue.Bool).value)
            SetupField.WIDGET_HOME_ONLY -> widgetPreferences.setHomeOnly((value as SetupValue.Bool).value)
            SetupField.WIDGET_HIDE_IN_APPS ->
                widgetPreferences.setHideInApps((value as SetupValue.StrList).values.toSet())
            SetupField.WIDGET_VISIBILITY_MODE ->
                WidgetVisibilityMode.fromKey((value as SetupValue.Str).value)
                    ?.let { widgetPreferences.setVisibilityMode(it) }
            SetupField.WIDGET_SHOW_IN_APPS ->
                widgetPreferences.setShowInApps((value as SetupValue.StrList).values.toSet())
            SetupField.WIDGET_WHITELIST_HOME ->
                widgetPreferences.setWhitelistHome((value as SetupValue.Bool).value)
            else -> Unit
        }
    }

    override suspend fun setWidgetAttached(enabled: Boolean) = withContext(mainDispatcher) {
        widgetPreferences.setEnabled(enabled)
        if (enabled) WidgetController.attach(appContext, WIDGET_REASON)
        else WidgetController.detach(WIDGET_REASON)
    }

    override fun setHudSpeedSign(enabled: Boolean) {
        hudController.setSpeedSignEnabled(enabled)
    }

    override fun setHudMode(mode: Int) {
        hudController.setMode(mode)
    }

    override fun setHudEnabled(enabled: Boolean) {
        hudController.setEnabled(enabled)
    }

    override fun writeBlindSpotPrefs(mutations: Map<SetupField, SetupValue>) {
        val editor = blindSpotRawPrefs.edit()
        for ((field, value) in mutations) {
            when (field) {
                SetupField.BLIND_SPOT_THRESHOLD_KMH ->
                    editor.putInt(BlindSpotPreferences.KEY_THRESHOLD_KMH, (value as SetupValue.IntVal).value)
                SetupField.BLIND_SPOT_PIP_WIDTH_PCT ->
                    editor.putInt(BlindSpotPreferences.KEY_PIP_WIDTH_PCT, (value as SetupValue.IntVal).value)
                SetupField.BLIND_SPOT_MAX_SHOW_SEC ->
                    editor.putInt(BlindSpotPreferences.KEY_MAX_SHOW_SEC, (value as SetupValue.IntVal).value)
                SetupField.BLIND_SPOT_BSD_GLOW ->
                    editor.putBoolean(BlindSpotPreferences.KEY_BSD_GLOW, (value as SetupValue.Bool).value)
                SetupField.BLIND_SPOT_BOTH_ON_MAIN ->
                    editor.putBoolean(BlindSpotPreferences.KEY_BOTH_ON_MAIN, (value as SetupValue.Bool).value)
                SetupField.BLIND_SPOT_BOTH_ON_CLUSTER ->
                    editor.putBoolean(BlindSpotPreferences.KEY_BOTH_ON_CLUSTER, (value as SetupValue.Bool).value)
                SetupField.BLIND_SPOT_PIP_ROTATE_90 ->
                    editor.putBoolean(BlindSpotPreferences.KEY_PIP_ROTATE_90, (value as SetupValue.Bool).value)
                else -> Unit
            }
        }
        editor.apply()
    }

    override fun setBlindSpotEnabled(enabled: Boolean) {
        BlindSpotPreferences.setEnabled(blindSpotRawPrefs, enabled)
    }

    override fun isFreeformSplitInUse(): Boolean = splitPreferences.isFreeformSplitInUse()

    override fun saveSplitMenuPair(pair: SplitPair) {
        splitPreferences.saveMenuPair(pair)
    }

    override fun setSplitNativeMode(enabled: Boolean) {
        splitPreferences.setNativeModeEnabled(enabled)
    }

    override fun setSplitEnabled(enabled: Boolean) {
        splitPreferences.setFeatureEnabled(enabled)
    }

    override fun syncSplitFreeformFlag(wasInUse: Boolean, nowInUse: Boolean, forceDisable: Boolean) {
        if (nowInUse) ClusterProjectionManager.armSplitRebootHintIfNeeded(appContext, true)
        else ClusterProjectionManager.clearSplitRebootHint(appContext)
        ClusterProjectionManager.realignFreeformFlag(
            appContext,
            helperClient,
            helperBootstrap,
            force = forceDisable && wasInUse && !nowInUse,
        )
    }

    override fun setAdbRestoreEnabled(enabled: Boolean) {
        adbRestoreManager.setEnabled(enabled)
        if (enabled) adbRestoreManager.requestAttempt(ADB_RESTORE_TRIGGER)
    }

    override fun writeVoicePrefs(mutations: Map<String, Any>) {
        writeSharedPrefs(voicePrefs, mutations)
    }

    override suspend fun applyVoiceLanguage(code: String) = withContext(mainDispatcher) {
        if (onVoiceLanguageChanged != null) {
            onVoiceLanguageChanged.invoke(code)
        } else {
            voicePrefs.edit().putString(VoiceLanguage.PREF_KEY, code).apply()
        }
    }

    override suspend fun applyAgentGender(gender: String) = withContext(mainDispatcher) {
        if (onAgentGenderChanged != null) {
            onAgentGenderChanged.invoke(gender)
        } else {
            voicePrefs.edit().putString(SetupPresetApplier.KEY_AGENT_GENDER, gender).apply()
        }
    }

    override fun reloadTtsEngine() {
        ttsEngine.reload()
    }

    // --- Snapshot readers ---

    private suspend fun readAppAndBatterySnapshot(out: MutableMap<SetupField, SetupValue>) {
        out[SetupField.APP_LANGUAGE] = SetupValue.Str(localePreferences.getLanguage() ?: DEFAULT_APP_LANGUAGE)
        out[SetupField.APP_FONT_SCALE] = SetupValue.FloatVal(localePreferences.getFontScale())
        out[SetupField.APP_UNITS] = SetupValue.Str(
            settingsRepository.getString(SettingsRepository.KEY_UNITS, SettingsRepository.DEFAULT_UNITS),
        )
        out[SetupField.APP_PRESSURE_UNIT] = SetupValue.Str(
            settingsRepository.getString(SettingsRepository.KEY_PRESSURE_UNIT, SettingsRepository.DEFAULT_PRESSURE_UNIT),
        )
        val currency = settingsRepository.getCurrency()
        out[SetupField.APP_CURRENCY] = SetupValue.Str(currency.code)
        if (currency.code == SettingsRepository.CUSTOM_CURRENCY_CODE) {
            out[SetupField.APP_CURRENCY_CUSTOM] = SetupValue.Str(currency.symbol)
        }
        out[SetupField.APP_MAP_TILE_SOURCE] = SetupValue.Str(settingsRepository.getMapTileSource())
        out[SetupField.APP_AUTO_CHECK_UPDATES] = SetupValue.Bool(UpdateChecker.isAutoCheckEnabled(appContext))
        out[SetupField.APP_QUIET_NOTIFICATION] = SetupValue.Bool(
            clusterPrefs.getBoolean(TrackingService.KEY_QUIET_NOTIFICATION, false),
        )

        out[SetupField.BATTERY_CHARGE_CONNECTOR] = SetupValue.Str(settingsRepository.getChargeConnector().key)
        val good = settingsRepository
            .getString(SettingsRepository.KEY_CONSUMPTION_GOOD, SettingsRepository.DEFAULT_CONSUMPTION_GOOD)
            .parseNumericSetting()?.toFloat() ?: SettingsRepository.DEFAULT_CONSUMPTION_GOOD.toFloat()
        val bad = settingsRepository
            .getString(SettingsRepository.KEY_CONSUMPTION_BAD, SettingsRepository.DEFAULT_CONSUMPTION_BAD)
            .parseNumericSetting()?.toFloat() ?: SettingsRepository.DEFAULT_CONSUMPTION_BAD.toFloat()
        out[SetupField.BATTERY_CONSUMPTION_GOOD] = SetupValue.FloatVal(good)
        out[SetupField.BATTERY_CONSUMPTION_BAD] = SetupValue.FloatVal(bad)
        out[SetupField.BATTERY_RANGE_CALC_METHOD] = SetupValue.Str(settingsRepository.getRangeCalcMethod())
    }

    private fun readWidgetSnapshot(out: MutableMap<SetupField, SetupValue>) {
        out[SetupField.WIDGET_ENABLED] = SetupValue.Bool(widgetPreferences.isEnabled())
        out[SetupField.WIDGET_ALPHA] = SetupValue.FloatVal(widgetPreferences.getAlpha())
        out[SetupField.WIDGET_SCALE] = SetupValue.FloatVal(widgetPreferences.getScale())
        out[SetupField.WIDGET_HIDE_ON_YOUTUBE] = SetupValue.Bool(widgetPreferences.isHideOnYoutube())
        out[SetupField.WIDGET_HOME_ONLY] = SetupValue.Bool(widgetPreferences.isHomeOnly())
        out[SetupField.WIDGET_HIDE_IN_APPS] = SetupValue.StrList(widgetPreferences.getHideInApps().sorted())
        out[SetupField.WIDGET_LEFT_TAP_ZONING] = SetupValue.Bool(widgetPreferences.isLeftTapZoningEnabled())
        out[SetupField.WIDGET_LEFT_TAP_MODE] = SetupValue.Str(widgetPreferences.getLeftTapMode().name)
        out[SetupField.WIDGET_LEFT_TAP_APP_PKG] = SetupValue.Str(widgetPreferences.getLeftTapAppPackage())
        out[SetupField.WIDGET_BUTTONS_ENABLED] = SetupValue.Bool(widgetPreferences.isButtonsEnabled())
        out[SetupField.WIDGET_VISIBILITY_MODE] = SetupValue.Str(widgetPreferences.getVisibilityMode().key)
        out[SetupField.WIDGET_SHOW_IN_APPS] = SetupValue.StrList(widgetPreferences.getShowInApps().sorted())
        out[SetupField.WIDGET_WHITELIST_HOME] = SetupValue.Bool(widgetPreferences.isWhitelistHome())
        out[SetupField.WIDGET_THEME] = SetupValue.Str(widgetPreferences.getTheme().key)
    }

    private fun readClusterAndHudSnapshot(out: MutableMap<SetupField, SetupValue>) {
        val prefs = clusterPrefs
        out[SetupField.CLUSTER_MIRROR_ENABLED] = SetupValue.Bool(
            prefs.getBoolean(ClusterProjectionManager.KEY_MIRROR_ENABLED, false),
        )
        out[SetupField.CLUSTER_DIRECT_PROJECTION] = SetupValue.Bool(
            ClusterProjectionManager.isDirectProjectionEnabled(appContext),
        )
        out[SetupField.CLUSTER_AUTO_CONTAINER] = SetupValue.Bool(
            ClusterProjectionManager.autoContainerEnabled(appContext),
        )
        out[SetupField.CLUSTER_PREFER_FULL_DISPLAY] = SetupValue.Bool(
            ClusterProjectionManager.isPreferFullDisplay(appContext),
        )
        out[SetupField.CLUSTER_MUSIC_CARD] = SetupValue.Bool(
            prefs.getBoolean(ClusterProjectionManager.KEY_CLUSTER_MUSIC_CARD, false),
        )
        out[SetupField.CLUSTER_TARGET_PACKAGE] = SetupValue.Str(
            prefs.getString(ClusterProjectionManager.KEY_TARGET_PACKAGE, NAVI_PACKAGE) ?: NAVI_PACKAGE,
        )
        out[SetupField.CLUSTER_WIDTH_PCT] = SetupValue.IntVal(
            prefs.getInt(ClusterProjectionManager.KEY_WIDTH_PCT, MAX_PROJECTION_PCT),
        )
        out[SetupField.CLUSTER_HEIGHT_PCT] = SetupValue.IntVal(
            prefs.getInt(ClusterProjectionManager.KEY_HEIGHT_PCT, MAX_PROJECTION_PCT),
        )
        out[SetupField.CLUSTER_OFFSET_X_PCT] = SetupValue.IntVal(
            prefs.getInt(ClusterProjectionManager.KEY_OFFSET_X_PCT, CENTER_OFFSET_PCT),
        )
        out[SetupField.CLUSTER_OFFSET_Y_PCT] = SetupValue.IntVal(
            prefs.getInt(ClusterProjectionManager.KEY_OFFSET_Y_PCT, CENTER_OFFSET_PCT),
        )
        out[SetupField.CLUSTER_SCALE_PCT] = SetupValue.IntVal(
            prefs.getInt(ClusterProjectionManager.KEY_SCALE_PCT, DEFAULT_SCALE_PCT),
        )
        out[SetupField.HUD_ENABLED] = SetupValue.Bool(hudController.isEnabled())
        out[SetupField.HUD_SPEED_SIGN] = SetupValue.Bool(hudController.isSpeedSignEnabled())
        out[SetupField.HUD_MODE] = SetupValue.IntVal(hudController.mode())
    }

    private fun readBlindSpotAndSplitSnapshot(out: MutableMap<SetupField, SetupValue>) {
        out[SetupField.BLIND_SPOT_ENABLED] = SetupValue.Bool(blindSpotPreferences.enabled)
        out[SetupField.BLIND_SPOT_THRESHOLD_KMH] = SetupValue.IntVal(blindSpotPreferences.thresholdKmh)
        out[SetupField.BLIND_SPOT_PIP_WIDTH_PCT] = SetupValue.IntVal(blindSpotPreferences.pipWidthPct)
        out[SetupField.BLIND_SPOT_MAX_SHOW_SEC] = SetupValue.IntVal(blindSpotPreferences.maxShowSec)
        out[SetupField.BLIND_SPOT_BSD_GLOW] = SetupValue.Bool(blindSpotPreferences.bsdGlow)
        out[SetupField.BLIND_SPOT_BOTH_ON_MAIN] = SetupValue.Bool(blindSpotPreferences.bothOnMain)
        out[SetupField.BLIND_SPOT_BOTH_ON_CLUSTER] = SetupValue.Bool(blindSpotPreferences.bothOnCluster)
        out[SetupField.BLIND_SPOT_PIP_ROTATE_90] = SetupValue.Bool(blindSpotPreferences.pipRotate90)

        out[SetupField.SPLIT_ENABLED] = SetupValue.Bool(splitPreferences.isFeatureEnabled())
        out[SetupField.SPLIT_NATIVE_MODE] = SetupValue.Bool(splitPreferences.isNativeModeEnabled())
        splitPreferences.getMenuPair()?.let { pair ->
            out[SetupField.SPLIT_WIDE_PKG] = SetupValue.Str(pair.widePkg)
            out[SetupField.SPLIT_NARROW_PKG] = SetupValue.Str(pair.narrowPkg)
            out[SetupField.SPLIT_NARROW_SIDE] = SetupValue.Str(pair.narrowSide.name.lowercase())
        }
    }

    private suspend fun readSystemAndAssistantSnapshot(out: MutableMap<SetupField, SetupValue>) {
        val voice = voicePrefs
        out[SetupField.SYSTEM_KNOB_PLAY_PAUSE] = SetupValue.Bool(
            clusterPrefs.getBoolean(ClusterProjectionManager.KEY_KNOB_PLAY_PAUSE, false),
        )
        out[SetupField.SYSTEM_ADB_RESTORE_ENABLED] = SetupValue.Bool(adbRestoreManager.isEnabled())
        out[SetupField.SYSTEM_ROUTE_NAVIGATOR] = SetupValue.Str(
            RouteNavigatorUris.normalize(voice.getString(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, null)),
        )
        out[SetupField.ASSISTANT_VOICE_LANGUAGE] = SetupValue.Str(
            VoiceLanguage.fromCode(voice.getString(VoiceLanguage.PREF_KEY, null)).code,
        )
        out[SetupField.ASSISTANT_AGENT_GENDER] = SetupValue.Str(
            if (voice.getString(SetupPresetApplier.KEY_AGENT_GENDER, DEFAULT_GENDER) == "f") "f" else DEFAULT_GENDER,
        )
        out[SetupField.ASSISTANT_AGENT_PERSONA] = SetupValue.Str(
            AgentPersona.fromId(voice.getString(SetupPresetApplier.KEY_AGENT_PERSONA, null)).id,
        )
        out[SetupField.ASSISTANT_CLOSE_AFTER_COMMAND] = SetupValue.Bool(
            voice.getBoolean(SetupPresetApplier.KEY_CLOSE_AFTER_COMMAND, false),
        )
        out[SetupField.ASSISTANT_TTS_ENABLED] = SetupValue.Bool(settingsRepository.isTtsEnabled())
        out[SetupField.ASSISTANT_TTS_RATE] = SetupValue.FloatVal(
            voice.getFloat(SetupPresetApplier.KEY_TTS_RATE, DEFAULT_TTS_RATE),
        )
        out[SetupField.ASSISTANT_TTS_LIVELINESS] = SetupValue.IntVal(
            voice.getInt(SetupPresetApplier.KEY_TTS_LIVELINESS, DEFAULT_TTS_LIVELINESS),
        )
    }

    // --- Helpers ---

    private fun writeSharedPrefs(prefs: SharedPreferences, mutations: Map<String, Any>) {
        val editor = prefs.edit()
        for ((key, value) in mutations) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
            }
        }
        editor.apply()
    }

    /** Mirrors SettingsViewModel.reconcileVoiceForLanguage without mutating state. */
    @Suppress("LongParameterList") // pure projection of current voice state against target language
    private fun willSwitchVoiceForLanguage(
        target: VoiceLanguage,
        gender: TtsGender,
        currentVoiceId: String,
        currentSource: String,
        readyVoices: Set<String>,
        hasOpenRouterKey: Boolean,
    ): Boolean {
        val currentVoice = TtsVoiceCatalog.byId(currentVoiceId)
        val (nextVoice, nextSource) = resolveVoiceForLanguage(
            target = target,
            gender = gender,
            currentVoice = currentVoice,
            currentSource = currentSource,
            readyVoices = readyVoices,
            hasOpenRouterKey = hasOpenRouterKey,
        )
        return nextVoice.id != currentVoice.id || nextSource != currentSource
    }

    /** Same on-disk layout check as TtsModelManager.isReady without requiring an OkHttpClient. */
    private fun scanReadyTtsVoices(context: Context): Set<String> = TtsVoiceCatalog.ALL
        .filter { voice ->
            val dir = File(context.filesDir, "tts/${voice.modelDirId}")
            val hasOnnx = dir.listFiles()?.any {
                it.isFile && it.name.endsWith(".onnx") && !it.name.startsWith("._")
            } == true
            when (voice.engine) {
                TtsVoiceEngine.PIPER ->
                    hasOnnx && File(dir, "tokens.txt").isFile && File(dir, "espeak-ng-data").isDirectory
                TtsVoiceEngine.VITS_MULTI ->
                    hasOnnx && File(dir, "tokens.txt").isFile && File(dir, "stress.tsv").isFile
                TtsVoiceEngine.SUPERTONIC ->
                    TtsModelManager.SUPERTONIC_FILES.all { File(dir, it).isFile }
            }
        }
        .map { it.id }
        .toSet()

    companion object {
        private const val DEFAULT_APP_LANGUAGE = "ru"
        private const val DEFAULT_GENDER = "m"
        private const val DEFAULT_TTS_RATE = 1.0f
        private const val DEFAULT_TTS_LIVELINESS = 33
        private const val KEY_TTS_VOICE = "tts_voice"
        private const val KEY_TTS_SOURCE = "tts_source"
        private const val LEGACY_OPENAI_SOURCE = "openai"
        private const val PREF_AGENT_ON_FOR_LANGUAGE = "agent_on_for_language"
        private const val WIDGET_REASON = "setup_preset"
        private const val ADB_RESTORE_TRIGGER = "preset"

        internal fun shouldWarnAgentToggle(
            currentLang: VoiceLanguage,
            targetLang: VoiceLanguage,
            agentEnabled: Boolean,
            agentOnForLanguage: Boolean,
        ): Boolean = (!targetLang.offline && (currentLang.offline || !agentEnabled)) ||
            (targetLang.offline && agentOnForLanguage && agentEnabled)

        /** Single voice-reconciliation policy shared by preset preview and [com.bydmate.app.ui.settings.SettingsViewModel]. */
        @Suppress("LongParameterList") // pure voice reconciliation policy across language, gender, and readiness
        internal fun resolveVoiceForLanguage(
            target: VoiceLanguage,
            gender: TtsGender,
            currentVoice: TtsVoice,
            currentSource: String,
            readyVoices: Set<String>,
            hasOpenRouterKey: Boolean,
        ): Pair<TtsVoice, String> {
            val nextVoice = if (currentVoice.speaks(target)) {
                currentVoice
            } else {
                val speaking = TtsVoiceCatalog.byGender(gender, target)
                speaking.firstOrNull { it.id in readyVoices } ?: speaking.firstOrNull() ?: currentVoice
            }
            val effectiveSource = effectiveTtsSource(currentSource, gender, target)
            val nextSource = if (effectiveSource != TtsRouter.OFFLINE) {
                effectiveSource
            } else {
                val offlineUsable = nextVoice.speaks(target) && nextVoice.id in readyVoices
                if (!offlineUsable && hasOpenRouterKey) OnlineVoiceCatalog.GEMINI else effectiveSource
            }
            return nextVoice to nextSource
        }
    }
}
