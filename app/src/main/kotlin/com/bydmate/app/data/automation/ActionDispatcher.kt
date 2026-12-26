package com.bydmate.app.data.automation

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import com.bydmate.app.R
import com.bydmate.app.cluster.ClusterMode
import com.bydmate.app.cluster.ClusterVoiceControl
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.data.nativestack.FidCatalogManager
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.telegram.TELEGRAM_REPORT_KIND
import com.bydmate.app.data.telegram.TelegramReporter
import com.bydmate.app.data.telegram.runReportAction
import com.bydmate.app.data.vehicle.BatchReadItem
import com.bydmate.app.data.vehicle.CommandTranslator
import com.bydmate.app.data.vehicle.DriveMode
import com.bydmate.app.data.vehicle.FrontSeatHeatState
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.RearSeatHeat
import com.bydmate.app.data.vehicle.SPOILER_ANTI_PINCH
import com.bydmate.app.data.vehicle.SPOILER_STANDING
import com.bydmate.app.data.vehicle.ScreenBacklightReply
import com.bydmate.app.data.vehicle.SeatChannel
import com.bydmate.app.data.vehicle.SeatChannelStorePrefs
import com.bydmate.app.data.vehicle.SeatGroup
import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.data.vehicle.VehicleWriteError
import com.bydmate.app.data.vehicle.WindowPane
import com.bydmate.app.data.vehicle.WiperServiceChannel
import com.bydmate.app.data.vehicle.WriteAllowlist
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.media.KnobPlayPause
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.media.NaviGoButton
import com.bydmate.app.navdata.NavPackages
import com.bydmate.app.service.TrackingService
import com.bydmate.app.split.MEDIACENTER_PKG
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitSide
import com.bydmate.app.split.SplitStartResult
import com.bydmate.app.util.AppStrings
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil

/**
 * [daemonRestarting]: the cluster projection failed because its daemon is restarting (retriable, not broken).
 * [errorCode]: optional machine-readable failure code for agent tools and diagnostics.
 */
data class DispatchResult(
    val success: Boolean,
    val reason: String? = null,
    val daemonRestarting: Boolean = false,
    val errorCode: String? = null,
    /** User-facing caveat on a successful dispatch (e.g. navigator fallback or Google Maps.me manual route). */
    val navigatorNote: String? = null,
)

private fun DispatchResult.withFallbackNote(note: String?): DispatchResult =
    if (success && note != null) copy(reason = note, navigatorNote = note) else this

@Singleton
@Suppress("LargeClass") // the one entry point for every automation action kind
class ActionDispatcher @Inject @Suppress("LongParameterList") constructor( // Hilt-injected dependencies
    private val vehicleApi: VehicleApi,
    private val helper: HelperClient,
    @ApplicationContext private val context: Context,
    private val voiceActions: dagger.Lazy<com.bydmate.app.voice.VoiceAutomationActions>,
    private val clusterVoiceControl: ClusterVoiceControl,
    private val audioCapture: com.bydmate.app.voice.AudioCapture,
    private val splitSessionManager: SplitSessionManager,
    private val appStrings: AppStrings,
    private val telegramReporter: dagger.Lazy<TelegramReporter>,
) {
    companion object {
        private const val TAG = "ActionDispatcher"
        private const val CHANNEL_SILENT_ID = "bydmate_automation_silent"
        private const val CHANNEL_SOUND_ID = "bydmate_automation_sound"
        private const val USER_NOTIF_BASE_ID = 10000
        private const val MINIMIZE_DELAY_MS = 3000L
        private const val AUTO_DIAL_DELAY_MS = 300L
        private const val BT_CALL_PACKAGE = "com.byd.bluetoothcall"
        private const val BT_CALL_ACTION_DIAL_HANGUP = "com.byd.btcall.action.DIAL_HANGUP"
        private const val BT_CALL_KEYCODE_DIAL = 313
        private const val YANDEX_MUSIC_PACKAGE = "ru.yandex.music"
        private val YOUTUBE_PACKAGES = listOf("anddea.youtube", "com.google.android.youtube")
        private const val NAVI_PACKAGE = "ru.yandex.yandexnavi"
        // Hard cap on user-set delay action (24 h); BYDMate only runs while the car is on.
        internal const val MAX_DELAY_MS = 86_400_000L
        private val BLOCKED_PATTERNS = listOf("发送CAN", "执行SHELL", "下电")

        /**
         * Did the driver ask to START moving («поехали туда»), not just to build the route?
         * Show-only ("где находится X") drops a pin and has nothing to start, so it ignores
         * the flag. Pure -- unit-testable without Android.
         */
        internal fun autoGoRequested(payload: JSONObject): Boolean =
            payload.optBoolean("go", false) && !payload.optBoolean("show", false)

        /**
         * True if [command] would OPEN a side window (车窗/主驾/副驾/后左/后右) --
         * gated above 120 km/h. Sunroof (天窗) and sunshade (遮阳帘) are NOT
         * included: sunroof has its own lower threshold, sunshade is interior and
         * ungated. Pure predicate -- unit-testable without Android deps.
         *
         * "打开N" sets the aperture to N%; N==0 is a CLOSE (safe at speed) and must
         * not be treated as an open. A bare "打开" with no percentage is treated
         * conservatively as an open. 全开/半开/通风 are always opens.
         *
         * Seat commands (座椅, e.g. 主驾座椅通风N档) share the 主驾/副驾 subject and the
         * 通风 keyword but are NOT apertures -- they must never be window-gated.
         */
        internal fun isWindowOpenCommand(command: String): Boolean {
            if (command.contains("座椅")) return false
            val subjects = listOf("车窗", "主驾", "副驾", "后左", "后右")
            if (subjects.none { command.contains(it) }) return false
            if (command.contains("关")) return false
            val opensViaPosition = POSITION_OPEN.find(command)
                ?.let { (positionPercent(it.groupValues[1]) ?: 0) > 0 }
                ?: command.contains("打开")        // bare "打开" (no %) -- treat as open
            val opensViaWord = listOf("全开", "半开", "通风").any { command.contains(it) }
            return opensViaPosition || opensViaWord
        }

        /**
         * The N of "打开N" when it is a percentage (0..100), else null: a number out of range or
         * too long for an Int names no known position, so the command is not an open (the write
         * path has no such command either). Never throws.
         */
        private fun positionPercent(digits: String): Int? = digits.toIntOrNull()?.takeIf { it in 0..100 }

        /**
         * True if [command] would OPEN the sunroof (天窗) -- gated above 80 km/h.
         * Close and stop commands are not gated. Pure predicate -- unit-testable
         * without Android deps.
         */
        internal fun isSunroofOpenCommand(command: String): Boolean {
            if (!command.contains("天窗")) return false
            if (command.contains("关")) return false
            val opensViaPosition = POSITION_OPEN.find(command)
                ?.let { (positionPercent(it.groupValues[1]) ?: 0) > 0 }
                ?: command.contains("打开")        // bare "打开" (no %) -- treat as open
            val opensViaWord = listOf("全开", "半开", "通风").any { command.contains(it) }
            return opensViaPosition || opensViaWord
        }

        /**
         * Returns a block reason if [command] is an aperture-open that is
         * forbidden at [speed], or null if the command is allowed. Sunshade (遮阳帘)
         * is interior and always returns null. Pure function -- unit-testable.
         *
         *  - Sunroof (天窗): blocked when speed > 80 or speed is null.
         *  - Windows (车窗/主驾/副驾/后左/后右): blocked when speed > 120 or speed is null.
         */
        internal fun speedGateBlockReason(command: String, speed: Int?): BlockReason? {
            if (isSunroofOpenCommand(command)) {
                val s = speed ?: return BlockReason.SpeedUnknown
                if (s > 80) return BlockReason.SunroofSpeed(s)
            }
            if (isWindowOpenCommand(command)) {
                val s = speed ?: return BlockReason.SpeedUnknown
                if (s > 120) return BlockReason.WindowsSpeed(s)
            }
            return null
        }

        /**
         * True if [command] unlocks the doors. "车门解锁" is the single canonical
         * unlock string across all catalogs (agent, voice, automation, Alice).
         */
        internal fun isDoorUnlockCommand(command: String): Boolean =
            command.contains("车门解锁")

        /**
         * Returns a block reason if [command] unlocks the doors while moving
         * faster than 30 km/h, or when speed is unknown (fail-closed, same
         * policy as the frunk gate). Locking is never gated. Pure function.
         */
        internal fun unlockGateBlockReason(command: String, speed: Int?): BlockReason? {
            if (!isDoorUnlockCommand(command)) return null
            val s = speed ?: return BlockReason.UnlockSpeedUnknown
            if (s > 30) return BlockReason.UnlockSpeed(s)
            return null
        }

        /** The drive mode [command] selects, or null when it is not a drive mode command. */
        internal fun driveModeOf(command: String): DriveMode? =
            CommandTranslator.resolve(command).singleOrNull()?.let { DriveMode.ofAction(it.actionName) }

        /**
         * Returns a block reason if [command] selects a terrain drive mode (snow, sand, mud,
         * mountain, rock, smart) above [DriveMode.TERRAIN_MAX_SPEED_KMH] or at unknown speed
         * (fail-closed). ECO, normal and sport switch at any speed, like BYD's own voice
         * assistant. Pure function.
         */
        internal fun driveModeGateBlockReason(command: String, speed: Int?): BlockReason? {
            if (driveModeOf(command)?.terrain != true) return null
            val s = speed ?: return BlockReason.DriveModeSpeedUnknown
            if (s > DriveMode.TERRAIN_MAX_SPEED_KMH) return BlockReason.DriveModeSpeed(s)
            return null
        }

        /**
         * True if [command] would OPEN the front trunk — a powered external panel
         * gated to standstill and Park (speed 0, gear 1). Close is not gated. Pure
         * predicate, kept in the companion so it is unit-testable without Android deps.
         */
        internal fun isFrontTrunkOpenCommand(command: String): Boolean =
            command.contains("前备箱") && command.contains("打开") && !command.contains("关")

        /**
         * Returns a block reason if [command] opens the front trunk while moving,
         * at unknown speed (fail-closed), or outside Park ([gear] != 1, including null).
         * Closing is never gated. Pure function.
         */
        internal fun frontTrunkGateBlockReason(command: String, speed: Int?, gear: Int? = null): BlockReason? {
            if (!isFrontTrunkOpenCommand(command)) return null
            val s = speed ?: return BlockReason.FrunkSpeedUnknown
            if (s > 0) return BlockReason.FrunkMoving(s)
            if (gear != 1) return BlockReason.FrunkNotParked
            return null
        }

        /**
         * True if [command] would OPEN the rear trunk / tailgate — "开后备箱".
         * Distinct from the front trunk (前备箱, isFrontTrunkOpenCommand). The
         * open string itself carries 开 (open), so a plain contains-check never
         * matches the close command 关后备箱. Pure predicate.
         */
        internal fun isRearTrunkOpenCommand(command: String): Boolean =
            command.contains("开后备箱")

        /**
         * Returns a block reason if [command] opens the rear trunk while moving,
         * at unknown speed (fail-closed), or outside Park ([gear] != 1, including null).
         * Closing is never gated. Pure function.
         */
        internal fun rearTrunkGateBlockReason(command: String, speed: Int?, gear: Int? = null): BlockReason? {
            if (!isRearTrunkOpenCommand(command)) return null
            val s = speed ?: return BlockReason.RearTrunkSpeedUnknown
            if (s > 0) return BlockReason.RearTrunkMoving(s)
            if (gear != 1) return BlockReason.RearTrunkNotParked
            return null
        }

        /**
         * П7 origin-based defense: true if this agent-initiated [action] is in
         * the dangerous tier and must be confirmed on-screen before it fires.
         * Dangerous = door unlock, rear/front trunk open, disabling sentry, or
         * placing a call. NOT windows/climate/sunroof/door-lock. Pure function —
         * unit-testable without Android.
         */
        internal fun isDangerousAction(action: ActionDef): Boolean = when (action.kind) {
            "param" -> isDoorUnlockCommand(action.command) ||
                isRearTrunkOpenCommand(action.command) ||
                isFrontTrunkOpenCommand(action.command)
            "sentry" -> action.payload == "0"
            "call" -> true
            // A toggle resolves to its command only at dispatch time, against the live
            // state. Locks and both trunks can resolve to an unlock / a trunk open,
            // so they are treated as dangerous whichever way they would flip.
            // Sentry rides here too: a flip may be a disable, same tier as the explicit "0".
            "toggle" -> action.payload in setOf(TOGGLE_LOCKS, TOGGLE_TRUNK, TOGGLE_FRONT_TRUNK, TOGGLE_SENTRY)
            else -> false
        }

        /** Settings.Global master switch of the BYD sentry mode (Centuri). */
        internal const val SENTRY_SETTING_KEY = "sentrymode_enabled_switch"

        // --- toggle targets ("toggle" action payload) ---

        internal const val TOGGLE_TRUNK = "trunk"
        internal const val TOGGLE_FRONT_TRUNK = "front_trunk"
        internal const val TOGGLE_SUNROOF = "sunroof"
        internal const val TOGGLE_LOCKS = "locks"
        internal const val TOGGLE_CLUSTER = "cluster"
        internal const val TOGGLE_SENTRY = "sentry"
        internal const val TOGGLE_HAZARD = "hazard"
        internal const val TOGGLE_CLIMATE = "climate"
        internal const val TOGGLE_SEAT_HEAT_DRIVER = "seat_heat_driver"
        internal const val TOGGLE_SEAT_HEAT_PASSENGER = "seat_heat_passenger"
        internal const val TOGGLE_SEAT_VENT_DRIVER = "seat_vent_driver"
        internal const val TOGGLE_SEAT_VENT_PASSENGER = "seat_vent_passenger"
        internal const val TOGGLE_STEERING_HEAT = "steering_heat"

        /** Targets a "toggle" action can flip, in picker order. */
        internal val TOGGLE_TARGETS = listOf(
            TOGGLE_TRUNK, TOGGLE_FRONT_TRUNK, TOGGLE_SUNROOF, TOGGLE_LOCKS, TOGGLE_CLUSTER,
            TOGGLE_SENTRY, TOGGLE_HAZARD, TOGGLE_CLIMATE,
            TOGGLE_SEAT_HEAT_DRIVER, TOGGLE_SEAT_HEAT_PASSENGER,
            TOGGLE_SEAT_VENT_DRIVER, TOGGLE_SEAT_VENT_PASSENGER,
            TOGGLE_STEERING_HEAT,
        )

        private val TOGGLE_TARGET_NAMES: Map<String, Int> = mapOf(
            TOGGLE_TRUNK to R.string.toggle_target_trunk,
            TOGGLE_FRONT_TRUNK to R.string.toggle_target_front_trunk,
            TOGGLE_SUNROOF to R.string.toggle_target_sunroof,
            TOGGLE_LOCKS to R.string.toggle_target_locks,
            TOGGLE_CLUSTER to R.string.toggle_target_cluster,
            TOGGLE_SENTRY to R.string.toggle_target_sentry,
            TOGGLE_HAZARD to R.string.toggle_target_hazard,
            TOGGLE_CLIMATE to R.string.toggle_target_climate,
            TOGGLE_SEAT_HEAT_DRIVER to R.string.toggle_target_seat_heat_driver,
            TOGGLE_SEAT_HEAT_PASSENGER to R.string.toggle_target_seat_heat_passenger,
            TOGGLE_SEAT_VENT_DRIVER to R.string.toggle_target_seat_vent_driver,
            TOGGLE_SEAT_VENT_PASSENGER to R.string.toggle_target_seat_vent_passenger,
            TOGGLE_STEERING_HEAT to R.string.toggle_target_steering_heat,
        )

        /** Localized name of a toggle target; null when the id is not a known target. */
        internal fun toggleTargetNameRes(target: String): Int? = TOGGLE_TARGET_NAMES[target]

        /** «Медиа: играть / пауза / трек»: explicit keys, never PLAY_PAUSE, so a step cannot flip the wrong way. */
        internal fun mediaKeyCode(payload: String?): Int? = when (payload) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> null
        }

        /** «Экран: выключить / включить» (#275): payload "0" / "1". */
        internal fun screenNameRes(payload: String?): Int? = when (payload) {
            "0" -> R.string.automation_action_screen_off
            "1" -> R.string.automation_action_screen_on
            else -> null
        }

        /** One word per answer of the daemon for the log and the trace; no answer is told apart by [daemonAlive]. */
        internal fun screenVerdict(reply: ScreenBacklightReply?, daemonAlive: Boolean): String = when (reply?.outcome) {
            null -> if (daemonAlive) "daemon_outdated" else "daemon_unreachable"
            HelperBinderProtocol.SCREEN_BACKLIGHT_CONFIRMED -> "confirmed"
            HelperBinderProtocol.SCREEN_BACKLIGHT_NOT_FOLLOWED -> "not_followed"
            HelperBinderProtocol.SCREEN_BACKLIGHT_ABSENT -> "absent"
            HelperBinderProtocol.SCREEN_BACKLIGHT_THREW -> "threw"
            else -> "unknown_${reply.outcome}"
        }

        internal fun mediaKeyNameRes(payload: String?): Int? = when (payload) {
            "play" -> R.string.automation_action_media_play
            "pause" -> R.string.automation_action_media_pause
            "play_pause" -> R.string.automation_action_media_play_pause
            else -> null
        }

        /** Resolves "play_pause" against active session states: pause if any plays, else play (#185). */
        internal fun resolvePlayPause(states: List<Int?>): String =
            if (states.any { it == PlaybackState.STATE_PLAYING }) "pause" else "play"

        /**
         * Outcome of resolving a "toggle" against the live state: either the concrete
         * command that flips it, or why it cannot be flipped right now.
         */
        internal sealed interface ToggleResolution {
            data class Command(val command: String) : ToggleResolution
            data object StateUnknown : ToggleResolution
            data object TrunkMoving : ToggleResolution
            data object UnknownTarget : ToggleResolution
        }

        /**
         * Pick the command that flips [target] from its current [state]. Pure — every
         * state semantic lives here so it is unit-testable without Android:
         *   trunk       2=closed, 1=open; anything else = tailgate in motion
         *   frontTrunk  2=closed, 1=open, 3=moving (measured on-car 2026-09-15)
         *   sunroof     aperture percent, 0=closed
         *   lockFL      1=unlocked, 2=locked
         *   turnSignal  6=hazard on (the mask holds while it blinks), anything else = off
         *   acStatus    0=off, 1=on
         *   seat steps  0=off, 1..5=level
         *   steering heat  2=on, 1=off (0 = no heater, 65535 = no CAN link: not a state)
         * The cluster target has no snapshot field and is resolved by the caller.
         * [lastSeatLevel] is the step a seat is turned back on with; it only matters for the
         * seat targets, where the snapshot says «off» but not «off from which step».
         */
        internal fun resolveToggleCommand(
            target: String,
            state: Int?,
            lastSeatLevel: Int = SeatLevelMemory.DEFAULT_LEVEL,
        ): ToggleResolution {
            if (target !in TOGGLE_TARGETS || target == TOGGLE_CLUSTER || target == TOGGLE_SENTRY) {
                return ToggleResolution.UnknownTarget
            }
            val value = state ?: return ToggleResolution.StateUnknown
            SeatLevelMemory.SEAT_COMMAND_PREFIX[target]?.let { prefix ->
                return resolveSeatToggle(value, prefix, lastSeatLevel)
            }
            return resolveStateToggle(target, value)
        }

        /** The non-seat targets of [resolveToggleCommand], against a known [value]. */
        private fun resolveStateToggle(target: String, value: Int): ToggleResolution = when (target) {
            TOGGLE_TRUNK -> resolveHatchToggle(value, "开后备箱", "关后备箱")
            TOGGLE_FRONT_TRUNK -> resolveHatchToggle(value, "前备箱打开", "前备箱关闭")
            TOGGLE_SUNROOF -> ToggleResolution.Command(
                if (value == 0) "天窗打开100" else "天窗打开0"
            )
            TOGGLE_HAZARD -> ToggleResolution.Command(
                if (value == TURN_SIGNAL_HAZARD) "双闪关闭" else "双闪打开"
            )
            TOGGLE_CLIMATE -> resolveClimateToggle(value)
            TOGGLE_STEERING_HEAT -> resolveSteeringHeatToggle(value)
            else -> resolveLocksToggle(value)   // TOGGLE_LOCKS -- the only target left
        }

        /** Why a param dispatch failed, as the step reason, always in the app language. Besides
         *  drive mode and the battery warm-up, the steering heat, HUD, rear seat heat, spoiler
         *  and wiper service channels report NotEquipped; spoiler and wiper service also report
         *  StateBlocked. The raw error (`value=-10011 sentinel returned` and the like) stays in
         *  the log only. */
        internal fun paramFailureReason(err: Throwable?, strings: AppStrings): String = when {
            err is VehicleWriteError && DriveMode.ofAction(err.action) != null -> driveModeFailureReason(err, strings)
            err is VehicleWriteError && err.action.startsWith("battery_preheat_") -> batteryPreheatFailureReason(err, strings)
            err is VehicleWriteError.NotEquipped -> strings.get(notEquippedText(err.action))
            err is VehicleWriteError.StateBlocked ->
                stateBlockedReason(err, strings) ?: strings.get(writeErrorText(err))
            err is VehicleWriteError.ReadbackMismatch && err.stuckPanes.isNotEmpty() ->
                stuckWindowsReason(err.stuckPanes, strings)
            else -> strings.get(writeErrorText(err))
        }

        private fun stateBlockedReason(err: VehicleWriteError.StateBlocked, strings: AppStrings): String? = when {
            err.action.startsWith("spoiler_") -> strings.get(spoilerBlockedText(err.details))
            err.action.startsWith("wiper_service_") -> strings.get(
                if (err.details == WiperServiceChannel.AUTO_WIPERS_VERDICT) R.string.wiper_service_auto_wipers_on
                else R.string.wiper_service_only_park,
            )
            err.action == "front_trunk_open" -> strings.get(R.string.gate_frunk_not_parked)
            err.action in REAR_TRUNK_OPEN_ACTIONS -> strings.get(R.string.gate_trunk_not_parked)
            else -> null
        }

        private fun writeErrorText(err: Throwable?): Int = when (err) {
            is VehicleWriteError.Unconfirmed -> R.string.auto_err_not_confirmed
            is VehicleWriteError.AllowlistMiss -> R.string.auto_err_not_supported
            is VehicleWriteError.OutOfRange -> R.string.auto_err_out_of_range
            is VehicleWriteError.HelperUnreachable -> R.string.auto_err_unreachable
            is VehicleWriteError.ReadbackMismatch -> R.string.auto_err_not_done
            is VehicleWriteError.Unsupported -> R.string.auto_err_unverified
            else -> R.string.auto_err_failed
        }

        private val REAR_TRUNK_OPEN_ACTIONS = setOf("trunk_open", "open_trunk")

        private fun stateBlockedErrorCode(err: VehicleWriteError.StateBlocked): String = when {
            err.action.startsWith("wiper_service_") && err.details == WiperServiceChannel.AUTO_WIPERS_VERDICT ->
                "auto_wipers_on"
            err.action.startsWith("wiper_service_") ||
                err.action == "front_trunk_open" ||
                err.action in REAR_TRUNK_OPEN_ACTIONS -> "park_required"
            else -> "state_blocked"
        }

        private fun paramFailureErrorCode(err: Throwable?): String = when (err) {
            is VehicleWriteError.NotEquipped -> "not_equipped"
            is VehicleWriteError.SpeedBlocked -> if (err.speed == null) "speed_unknown" else "speed_limit"
            is VehicleWriteError.StateBlocked -> stateBlockedErrorCode(err)
            is VehicleWriteError.HelperUnreachable -> "helper_unreachable"
            is VehicleWriteError.OutOfRange -> "out_of_range"
            is VehicleWriteError.AllowlistMiss -> "not_supported"
            is VehicleWriteError.Unconfirmed, is VehicleWriteError.ReadbackMismatch -> "not_confirmed"
            else -> "failed"
        }

        /** True when [command] is allowed or refused by speed: frunk open, rear trunk open,
         *  unlock, terrain drive modes, window and sunroof opens. */
        internal fun isSpeedGated(command: String): Boolean =
            isFrontTrunkOpenCommand(command) || isRearTrunkOpenCommand(command) ||
                isDoorUnlockCommand(command) ||
                driveModeOf(command)?.terrain == true ||
                isSunroofOpenCommand(command) || isWindowOpenCommand(command)

        /** The gate of a speed-gated [command] decided on [speed] alone; every gated command,
         *  windows and sunroof included, fails closed when [speed] is null. Pure function. */
        internal fun speedOnlyBlockReason(command: String, speed: Int?): BlockReason? {
            if (BLOCKED_PATTERNS.any { command.contains(it) }) return BlockReason.Forbidden
            frontTrunkGateBlockReason(command, speed)?.let { return it }
            rearTrunkGateBlockReason(command, speed)?.let { return it }
            unlockGateBlockReason(command, speed)?.let { return it }
            driveModeGateBlockReason(command, speed)?.let { return it }
            return speedGateBlockReason(command, speed)
        }

        /** How long the direct speed read before a gated step may take. */
        private const val GATE_SPEED_READ_TIMEOUT_MS = 1_000L

        /** A failed drive mode switch: too fast, not on this car, flotation, no change, or no answer. */
        private fun driveModeFailureReason(err: VehicleWriteError, strings: AppStrings): String = when (err) {
            is VehicleWriteError.SpeedBlocked -> err.speed
                ?.let { strings.get(R.string.gate_drive_mode_speed, it) }
                ?: strings.get(R.string.gate_drive_mode_speed_unknown)
            is VehicleWriteError.NotEquipped -> strings.get(R.string.drive_mode_not_supported)
            is VehicleWriteError.StateBlocked -> strings.get(R.string.drive_mode_flotation)
            is VehicleWriteError.ReadbackMismatch -> strings.get(R.string.drive_mode_not_changed)
            else -> strings.get(R.string.drive_mode_failed)
        }

        /** A refused battery warm-up (#311): not on this car, a charge gun connected, or a warm battery. */
        private fun batteryPreheatFailureReason(err: VehicleWriteError, strings: AppStrings): String = when (err) {
            is VehicleWriteError.NotEquipped -> strings.get(R.string.battery_preheat_not_equipped)
            is VehicleWriteError.StateBlocked -> strings.get(R.string.battery_preheat_gun_connected)
            is VehicleWriteError.NotNeeded -> strings.get(R.string.battery_preheat_not_needed)
            else -> strings.get(writeErrorText(err))
        }

        /** Why the car holds a spoiler command: anti-pinch, the standstill guard, or its own refusal. */
        private fun spoilerBlockedText(details: String): Int = when {
            details == SPOILER_ANTI_PINCH -> R.string.spoiler_anti_pinch
            details.startsWith(SPOILER_STANDING) -> R.string.spoiler_standing
            else -> R.string.spoiler_blocked
        }

        /** Each channel that reports NotEquipped names its own function; steering heat is the rest. */
        private fun notEquippedText(action: String): Int = when {
            action.startsWith("hud_") -> R.string.hud_not_equipped
            action.startsWith("spoiler_") -> R.string.spoiler_not_equipped
            action.startsWith("wiper_service_") -> R.string.wiper_service_not_equipped
            action in RearSeatHeat.ACTIONS -> R.string.rear_seat_heat_not_equipped
            action.startsWith("steering_heat_level_") -> R.string.steering_heat_level_not_equipped
            else -> R.string.steering_heat_not_equipped
        }

        /** «окно водителя не сдвинулось…» for one pane, «не сдвинулись с места: …» for several. */
        private fun stuckWindowsReason(panes: List<WindowPane>, strings: AppStrings): String {
            val names = panes.map { strings.get(windowPaneName(it)) }
            return if (names.size == 1) strings.get(R.string.window_stuck_one, names[0])
            else strings.get(R.string.window_stuck_many, names.joinToString(", "))
        }

        private fun windowPaneName(pane: WindowPane): Int = when (pane) {
            WindowPane.DRIVER -> R.string.window_pane_driver
            WindowPane.PASSENGER -> R.string.window_pane_passenger
            WindowPane.REAR_LEFT -> R.string.window_pane_rear_left
            WindowPane.REAR_RIGHT -> R.string.window_pane_rear_right
            WindowPane.OTHER -> R.string.window_pane_other
        }

        /** Hazard blinkers: the turn-signal mask reads 6 while they run. */
        private const val TURN_SIGNAL_HAZARD = 6

        /** Climate: 1=on, 0=off; a firmware answering anything else is not reporting a state. */
        private fun resolveClimateToggle(value: Int): ToggleResolution = when (value) {
            1 -> ToggleResolution.Command("关闭空调")
            0 -> ToggleResolution.Command("自动空调")
            else -> ToggleResolution.StateUnknown
        }

        /** Steering wheel heat: 2=on, 1=off; anything else is not a heater state. */
        private fun resolveSteeringHeatToggle(value: Int): ToggleResolution = when (value) {
            2 -> ToggleResolution.Command("关闭方向盘加热")
            1 -> ToggleResolution.Command("方向盘加热")
            else -> ToggleResolution.StateUnknown
        }

        /**
         * A seat running at any step goes off; a seat that is off comes back at [lastLevel] —
         * the step the driver last asked for through the app, or the middle one.
         */
        private fun resolveSeatToggle(value: Int, prefix: String, lastLevel: Int): ToggleResolution =
            when {
                value > 0 -> ToggleResolution.Command("${prefix}关闭")
                value == 0 -> ToggleResolution.Command("$prefix${lastLevel}档")
                else -> ToggleResolution.StateUnknown
            }

        /**
         * Hatch position (front and rear share the enum): 2=closed, 1=open; any other
         * step (3 = travelling on the frunk) means it is still moving. Measured on the
         * frunk on-car 2026-09-15 (2→3→1 opening, 1→3→2 closing); the rear tailgate is
         * manual on that car, so only its closed value (2) was seen — same family assumed.
         */
        private fun resolveHatchToggle(value: Int, open: String, close: String): ToggleResolution =
            when (value) {
                2 -> ToggleResolution.Command(open)
                1 -> ToggleResolution.Command(close)
                else -> ToggleResolution.TrunkMoving
            }

        /** Driver door lock: 1=unlocked, 2=locked; anything else is not a lock state. */
        private fun resolveLocksToggle(value: Int): ToggleResolution = when (value) {
            1 -> ToggleResolution.Command("车门上锁")
            2 -> ToggleResolution.Command("车门解锁")
            else -> ToggleResolution.StateUnknown
        }

        private val POSITION_OPEN = Regex("打开(\\d+)")

        /**
         * Full safety gate for a raw vehicle command: blocked patterns, frunk and
         * rear trunk parked-only, door unlock above 30 km/h, terrain drive modes
         * above 15 km/h, window/sunroof speed limits. Frunk, rear trunk, unlock and
         * terrain modes fail closed on missing telemetry; window/sunroof checks are
         * skipped when [data] is null (existing semantics -- callers that need
         * fail-closed window behavior check the snapshot themselves).
         * Pure function -- unit-testable and reusable by manual dispatch paths.
         */
        internal fun safetyBlockReason(command: String, data: DiParsData?): BlockReason? {
            if (BLOCKED_PATTERNS.any { command.contains(it) }) return BlockReason.Forbidden
            // Frunk and rear trunk are powered external panels — fail SAFE. Checked BEFORE
            // the data==null guard so missing telemetry (or unknown speed) blocks the open
            // rather than allowing it. Neither aperture may open outside standstill + Park.
            frontTrunkGateBlockReason(command, data?.speed, data?.gear)?.let { return it }
            rearTrunkGateBlockReason(command, data?.speed, data?.gear)?.let { return it }
            // Door unlock is a safety gate like the frunk: checked BEFORE the
            // data==null guard so unknown speed blocks the unlock.
            unlockGateBlockReason(command, data?.speed)?.let { return it }
            // Terrain drive modes fail closed on unknown speed too.
            driveModeGateBlockReason(command, data?.speed)?.let { return it }
            if (data == null) return null
            return speedGateBlockReason(command, data.speed)
        }

        /** Clamp a requested media volume level to the device's valid [0, max] range. Pure — unit-testable. */
        internal fun clampVolume(level: Int, max: Int): Int = level.coerceIn(0, max.coerceAtLeast(0))

        /** Parse a media_volume payload into a concrete operation. Pure, unit-testable.
         *  Plain int -> set+clamp (back-compat with automation actions); "+k"/"-k" ->
         *  step from current+clamp; "mute"/"unmute" -> AudioManager mute. */
        internal fun resolveVolumeOp(payload: String, current: Int, max: Int): VolumeOp {
            if (payload == "mute") return VolumeOp.Mute
            if (payload == "unmute") return VolumeOp.Unmute
            val signed = payload.startsWith("+") || payload.startsWith("-")
            val n = payload.toIntOrNull() ?: return VolumeOp.Invalid
            val target = if (signed) current + n else n
            return VolumeOp.SetTo(clampVolume(target, max))
        }
    }

    /**
     * Why a command was refused by a safety gate. The gate functions stay pure
     * (no Context) and return this; [toText] renders it in the app's language —
     * the gates run off an Activity, so the raw application context would follow
     * the head unit's system locale instead (#162).
     */
    sealed class BlockReason {
        abstract val errorCode: String
        protected abstract fun render(lc: Context): String

        fun toText(context: Context): String = render(context.appLocalizedContext())

        data object SpeedUnknown : BlockReason() {
            override val errorCode = "speed_unknown"
            override fun render(lc: Context) = lc.getString(R.string.gate_speed_unknown)
        }

        data class SunroofSpeed(val speed: Int) : BlockReason() {
            override val errorCode = "speed_limit"
            override fun render(lc: Context) = lc.getString(R.string.gate_sunroof_speed, speed)
        }

        data class WindowsSpeed(val speed: Int) : BlockReason() {
            override val errorCode = "speed_limit"
            override fun render(lc: Context) = lc.getString(R.string.gate_windows_speed, speed)
        }

        data object UnlockSpeedUnknown : BlockReason() {
            override val errorCode = "speed_unknown"
            override fun render(lc: Context) = lc.getString(R.string.gate_unlock_speed_unknown)
        }

        data class UnlockSpeed(val speed: Int) : BlockReason() {
            override val errorCode = "speed_limit"
            override fun render(lc: Context) = lc.getString(R.string.gate_unlock_speed, speed)
        }

        data object Forbidden : BlockReason() {
            override val errorCode = "forbidden"
            override fun render(lc: Context) = lc.getString(R.string.gate_forbidden_command)
        }

        data object FrunkSpeedUnknown : BlockReason() {
            override val errorCode = "speed_unknown"
            override fun render(lc: Context) = lc.getString(R.string.gate_frunk_speed_unknown)
        }

        data class FrunkMoving(val speed: Int) : BlockReason() {
            override val errorCode = "park_required"
            override fun render(lc: Context) = lc.getString(R.string.gate_frunk_moving, speed)
        }

        data object FrunkNotParked : BlockReason() {
            override val errorCode = "park_required"
            override fun render(lc: Context) = lc.getString(R.string.gate_frunk_not_parked)
        }

        data object RearTrunkSpeedUnknown : BlockReason() {
            override val errorCode = "speed_unknown"
            override fun render(lc: Context) = lc.getString(R.string.gate_trunk_speed_unknown)
        }

        data class RearTrunkMoving(val speed: Int) : BlockReason() {
            override val errorCode = "park_required"
            override fun render(lc: Context) = lc.getString(R.string.gate_trunk_moving, speed)
        }

        data object RearTrunkNotParked : BlockReason() {
            override val errorCode = "park_required"
            override fun render(lc: Context) = lc.getString(R.string.gate_trunk_not_parked)
        }

        data object DriveModeSpeedUnknown : BlockReason() {
            override val errorCode = "speed_unknown"
            override fun render(lc: Context) = lc.getString(R.string.gate_drive_mode_speed_unknown)
        }

        data class DriveModeSpeed(val speed: Int) : BlockReason() {
            override val errorCode = "speed_limit"
            override fun render(lc: Context) = lc.getString(R.string.gate_drive_mode_speed, speed)
        }
    }

    sealed interface VolumeOp {
        data class SetTo(val level: Int) : VolumeOp
        data object Mute : VolumeOp
        data object Unmute : VolumeOp
        data object Invalid : VolumeOp
    }

    private val notifCounter = AtomicInteger(USER_NOTIF_BASE_ID)

    // Test seam: real impl asks MediaSessionManager for active sessions via our listener component.
    /** Test seam -- the freshest poll a "toggle" resolves its state against. */
    internal var liveSnapshot: () -> DiParsData? = { TrackingService.lastData.value }

    /** Test seam -- the direct speed read a speed-gated step is decided on, rounded UP like
     *  the drive mode guard (15.1 km/h is 16, not 15). Null when the read fails or times out. */
    internal var readSpeedNow: suspend () -> Int? = {
        withTimeoutOrNull(GATE_SPEED_READ_TIMEOUT_MS) { readSpeedViaDaemon() }?.let { ceil(it).toInt() }
    }

    /**
     * The speed through the helper daemon, not ADB: an ADB read waits on a JVM monitor a timeout
     * cannot interrupt, the daemon's transport lock is a coroutine mutex it can (review
     * 2026-09-27). Every step this gates writes through the daemon anyway. A single-item tx=7
     * batch read, decoded like NativeParsReader decodes one: sentinel bits -> null.
     */
    private suspend fun readSpeedViaDaemon(): Float? {
        val address = FidAddresses.of("speed")
        val (status, word) = helper.readBatch(listOf(BatchReadItem(tx = 7, dev = address.device, fid = address.fid)))
            ?.singleOrNull() ?: return null
        return if (status != 0) null else SentinelDecoder.parseFloatFromShellInt(word)
    }

    /** Test seam -- direct gear read (1=Park) for Park-gated commands. Null when the read fails or times out. */
    internal var readGearNow: suspend () -> Int? = {
        withTimeoutOrNull(GATE_SPEED_READ_TIMEOUT_MS) { readGearViaDaemon() }
    }

    /** Direct tx=5 batch read of the gear fid through the helper daemon; sentinel or non-zero status -> null. */
    private suspend fun readGearViaDaemon(): Int? {
        val address = FidAddresses.of("gear")
        val (status, word) = helper.readBatch(listOf(BatchReadItem(tx = 5, dev = address.device, fid = address.fid)))
            ?.singleOrNull() ?: return null
        return if (status != 0) null else SentinelDecoder.decodeInt(word)
    }

    /** Last seat step asked for per seat, so a «toggle» can bring the seat back to it. */
    internal var seatLevelMemory = SeatLevelMemory(context)

    /**
     * Test seam -- how long to wait for the cluster projection to actually come up. 15 s in
     * total: direct projection on a Sea Lion 07 takes 5-6 s (issue #263).
     */
    internal var clusterPollIntervalMs = 500L
    internal var clusterPollAttempts = 30

    internal var activeMediaControllers: () -> List<MediaController> = {
        MediaSessionListenerService.activeControllers(context)
    }

    /**
     * Test seam -- PLAY or PAUSE to a session through its transport controls, which reach the
     * player's onPlay/onPause even when it handles only PLAY_PAUSE as a media button; false when
     * the session token died.
     */
    internal var sendMediaKey: (MediaController, Int) -> Boolean = { controller, keyCode ->
        runCatching {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY -> controller.transportControls.play()
                KeyEvent.KEYCODE_MEDIA_NEXT -> controller.transportControls.skipToNext()
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> controller.transportControls.skipToPrevious()
                else -> controller.transportControls.pause()
            }
        }.isSuccess
    }

    /** Package of the last session a «pause» step paused while it was playing; never persisted (#275). */
    @Volatile private var lastPausedPkg: String? = null

    init {
        createUserChannels()
    }

    suspend fun dispatch(action: ActionDef, data: DiParsData?): DispatchResult = try {
        when (action.kind) {
            "param" -> dispatchParam(action)
            "notification", "notification_silent", "notification_sound" -> showNotification(action)
            "app_launch" -> launchApp(action)
            "app_close" -> closeApp(action)
            "call" -> dial(action)
            "navigate" -> navigate(action)
            "url" -> openUrl(action)
            "yandex_music" -> launchYandexMusic(action)
            "youtube" -> launchYoutube(action)
            "go_home" -> goHome()
            "go_back" -> goBack()
            "delay" -> dispatchDelay(action)
            // The wait itself belongs to whoever runs the rule (WaitConditionRunner): there is nothing to send.
            WaitConditionAction.KIND -> WaitConditionSpec.fromJson(action.payload)?.let { DispatchResult(true) }
                ?: DispatchResult(false, appStrings.get(R.string.auto_log_wait_invalid))
            "media_volume" -> setMediaVolume(action)
            "media_key" -> dispatchMediaKey(action)
            "sentry" -> dispatchSentry(action)
            "hotspot" -> dispatchHotspot(action)
            "screen" -> dispatchScreen(action)
            "cluster_projection" -> dispatchClusterProjection(action)
            "toggle" -> dispatchToggle(action, data)
            "speak" -> dispatchSpeak(action)
            "agent_query" -> dispatchAgentQuery(action)
            "split_screen" -> dispatchSplitScreen(action)
            "split_screen_close" -> dispatchSplitScreenClose()
            "split_screen_toggle" -> dispatchSplitScreenToggle()
            TELEGRAM_REPORT_KIND -> telegramReporter.get().runReportAction(action, appStrings)
            else -> DispatchResult(false, "Unknown action kind: ${action.kind}")
        }
    } catch (e: Exception) {
        // CancellationException must propagate so the voice routing job can be
        // cancelled by the orb hard-stop without swallowing the signal as a failure.
        if (e is CancellationException) throw e
        // Class name only: an exception message can carry the intent URI (tokens, coordinates).
        Log.e(TAG, "dispatch failed for kind=${action.kind}: ${e.javaClass.simpleName}")
        DispatchResult(false, e.javaClass.simpleName, errorCode = "failed")
    }

    // --- media key (#212, #275) ---

    /**
     * Sends PLAY or PAUSE to the session the volume-knob press would pick. Only a running player
     * is reached: no session is a failed step, with no AudioManager fallback, because on V1.6 a
     * global media key lets com.byd.mediacenter switch the audio source.
     * The stock mediacenter keeps a session in NONE/STOPPED (or with no state) while nothing plays,
     * and play/pause to it starts Kuwo (#275), so that session is not a candidate; STOPPED sessions of other players
     * stay, some of them resume from STOPPED.
     * A mediacenter session left PAUSED after a pause we sent to another, playing player is not
     * resumed by the next play (#275); a PLAYING session still wins, and a pause we send to the
     * playing stock player itself resets that. The memory lives as long as the process.
     */
    private fun dispatchMediaKey(action: ActionDef): DispatchResult {
        val isToggle = action.payload == "play_pause"
        if (!isToggle && mediaKeyCode(action.payload) == null) {
            return DispatchResult(false, appStrings.get(R.string.dispatch_media_key_invalid))
        }
        val all = runCatching { activeMediaControllers() }.getOrDefault(emptyList())
        val effectivePayload = if (isToggle) {
            resolvePlayPause(all.map { it.playbackState?.state })
        } else {
            action.payload
        }
        val keyCode = mediaKeyCode(effectivePayload)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_media_key_invalid))
        val sessions = all.joinToString(" ") { mediaSessionTag(it) }
        val kept = all.filterNot { isIdleStockSession(it) }
        val controllers = if (skipsPausedStock(keyCode)) kept.filterNot { isPausedStockSession(it) } else kept
        val index = KnobPlayPause.pickTarget(
            controllers.map { KnobPlayPause.SessionSnapshot(it.packageName, it.playbackState?.state) })
        if (index == null) {
            Log.w(TAG, if (controllers.size < kept.size) {
                "media key ${action.payload}: stock player paused, last paused $lastPausedPkg gone: skipped"
            } else {
                "media key ${action.payload}: no media session sessions=[$sessions]"
            })
            return DispatchResult(false, appStrings.get(R.string.dispatch_media_no_session))
        }
        val target = controllers[index]
        val wasPlaying = target.playbackState?.state == PlaybackState.STATE_PLAYING
        val ok = sendMediaKey(target, keyCode)
        if (ok && keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE && wasPlaying) lastPausedPkg = target.packageName
        Log.i(TAG, "media key ${action.payload} -> ${target.packageName} ok=$ok sessions=[$sessions]")
        return if (ok) DispatchResult(true)
        else DispatchResult(false, appStrings.get(R.string.dispatch_media_key_failed, target.packageName))
    }

    private fun isIdleStockSession(c: MediaController): Boolean {
        val state = c.playbackState?.state
        return c.packageName == MEDIACENTER_PKG &&
            (state == null || state == PlaybackState.STATE_NONE || state == PlaybackState.STATE_STOPPED)
    }

    private fun isPausedStockSession(c: MediaController): Boolean =
        c.packageName == MEDIACENTER_PKG && c.playbackState?.state == PlaybackState.STATE_PAUSED

    private fun skipsPausedStock(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_MEDIA_PLAY && lastPausedPkg != null && lastPausedPkg != MEDIACENTER_PKG

    /** pkg:state:t1 when the session's metadata carries a title, else pkg:state:t0. */
    private fun mediaSessionTag(c: MediaController): String {
        val titled = runCatching { !c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() }
            .getOrDefault(false)
        return "${c.packageName}:${c.playbackState?.state}:t${if (titled) 1 else 0}"
    }

    // --- sentry mode (Settings.Global via helper daemon) ---

    private suspend fun dispatchSentry(action: ActionDef): DispatchResult {
        val value = when (action.payload) {
            "1" -> 1
            "0" -> 0
            else -> return DispatchResult(false, appStrings.get(R.string.dispatch_sentry_invalid_state))
        }
        val ok = helper.putGlobalSetting(SENTRY_SETTING_KEY, value)
        return if (ok) DispatchResult(true)
        else DispatchResult(false, appStrings.get(R.string.dispatch_sentry_failed))
    }

    // --- hotspot (Wi-Fi tethering via helper daemon, shell uid holds TETHER_PRIVILEGED) ---

    private suspend fun dispatchHotspot(action: ActionDef): DispatchResult {
        val enable = when (action.payload) {
            "1" -> true
            "0" -> false
            else -> return DispatchResult(false, appStrings.get(R.string.dispatch_hotspot_invalid_state))
        }
        val ok = helper.setHotspot(enable)
        return if (ok) DispatchResult(true)
        else DispatchResult(false, appStrings.get(R.string.dispatch_hotspot_failed))
    }

    // --- screen backlight (#275, the stock screen-off call inside the helper daemon; no speed gate, as the stock button) ---

    /**
     * Only a status the daemon read back makes the step a success. No answer is the same text
     * for the driver whether the daemon is gone or is an old one still running after an update
     * (it does not know the transaction); the log and the trace tell the two apart.
     */
    private suspend fun dispatchScreen(action: ActionDef): DispatchResult {
        val on = when (action.payload) {
            "1" -> true
            "0" -> false
            else -> return DispatchResult(false, appStrings.get(R.string.dispatch_screen_invalid_state))
        }
        val reply = helper.setScreenBacklight(on)
        val verdict = screenVerdict(reply, daemonAlive = reply != null || helper.isAlive())
        val want = if (on) "on" else "off"
        Log.i(TAG, "screen want=$want verdict=$verdict status=${reply?.status} detail=${reply?.detail}")
        Trace.event(
            TraceArea.CAR, "screen", "want" to want, "verdict" to verdict, "status" to reply?.status,
            "detail" to reply?.detail, by = Trace.cause(),
        )
        return when (reply?.outcome) {
            HelperBinderProtocol.SCREEN_BACKLIGHT_CONFIRMED -> DispatchResult(true)
            null -> DispatchResult(false, appStrings.get(R.string.auto_err_unreachable), errorCode = "helper_unreachable")
            HelperBinderProtocol.SCREEN_BACKLIGHT_NOT_FOLLOWED ->
                DispatchResult(false, appStrings.get(R.string.auto_err_not_confirmed), errorCode = "not_confirmed")
            HelperBinderProtocol.SCREEN_BACKLIGHT_ABSENT ->
                DispatchResult(false, appStrings.get(R.string.dispatch_screen_not_available), errorCode = "not_equipped")
            else -> DispatchResult(false, appStrings.get(R.string.auto_err_failed), errorCode = "failed")
        }
    }

    // --- cluster projection (steering-wheel star key path, via ClusterVoiceControl) ---

    /**
     * ClusterVoiceControl.apply() is fire-and-forget (async setMode under the manager's mutex,
     * like the star key), so the only honest verdict comes from reading the mode back. We wait
     * for it up to [clusterPollAttempts] x [clusterPollIntervalMs] and report a failure when the
     * projection never reached the requested state.
     *
     * This applies to automation-origin dispatches too, by design: a rule whose "projection on"
     * step silently did nothing must show up as a failed step, exactly like a rejected vehicle
     * write. The gate semantics above (speed limits, CAN/SHELL blocking) are untouched -- this
     * only changes what a dispatched-but-ineffective projection reports.
     */
    private suspend fun dispatchClusterProjection(action: ActionDef): DispatchResult {
        val on = when (action.payload) {
            "1" -> true
            "0" -> false
            else -> return DispatchResult(false, appStrings.get(R.string.dispatch_cluster_invalid_state))
        }
        val want = if (on) ClusterMode.FULLSCREEN else ClusterMode.OFF
        clusterVoiceControl.apply(on)
        repeat(clusterPollAttempts) {
            if (clusterVoiceControl.projectionMode() == want) return DispatchResult(true)
            delay(clusterPollIntervalMs)
        }
        if (clusterVoiceControl.projectionMode() == want) return DispatchResult(true)
        val daemonRestarting = clusterVoiceControl.lastFailure() == "daemon"
        val reason = if (daemonRestarting) {
            appStrings.get(R.string.dispatch_cluster_daemon_restarting)
        } else if (on) {
            appStrings.get(R.string.dispatch_cluster_not_on)
        } else {
            appStrings.get(R.string.dispatch_cluster_not_off)
        }
        Log.w(TAG, "cluster projection did not reach $want: $reason")
        return DispatchResult(false, reason, daemonRestarting)
    }

    // --- toggle (flip a panel / the locks / the projection from its current state) ---

    /**
     * "toggle": read the target's current state, then dispatch the opposite command through
     * [dispatch] itself — so the resolved command passes the very same speed gates and
     * confirmation rules as a hand-picked action. A state the car does not report is never
     * guessed: the step fails with a reason the user can read.
     *
     * The state comes from the CURRENT poll, not from [data]: a rule hands every step the one
     * snapshot taken before the rule started, so "toggle → delay → toggle" would resolve the
     * second step against the state from before the first one and flip the panel the same way
     * twice. [data] stays as the fallback for callers that dispatch without a running poll.
     */
    private suspend fun dispatchToggle(action: ActionDef, data: DiParsData?): DispatchResult {
        val lc = context.appLocalizedContext()
        val target = action.payload.orEmpty()
        val targetName = toggleTargetNameRes(target)?.let { lc.getString(it) }
            ?: return DispatchResult(false, lc.getString(R.string.toggle_unknown_target, target))

        val polled = liveSnapshot()
        val live = polled ?: data
        val src = if (polled != null) "live" else "step"

        if (target == TOGGLE_CLUSTER) return dispatchClusterToggle(action, live, src)
        if (target == TOGGLE_SENTRY) return dispatchSentryToggle(action, live)

        val state = toggleState(target, live)
        val lastLevel = seatLevelMemory.lastLevel(target)
        return when (val resolution = resolveToggleCommand(target, state, lastLevel)) {
            is ToggleResolution.Command -> {
                Log.i(TAG, "toggle $target: src=$src state=$state -> ${resolution.command}")
                dispatch(action.copy(command = resolution.command, kind = "param", payload = null), live)
            }
            ToggleResolution.TrunkMoving -> {
                Log.w(TAG, "toggle $target: src=$src state=$state -> refused (moving)")
                DispatchResult(false, lc.getString(R.string.toggle_trunk_moving))
            }
            ToggleResolution.StateUnknown, ToggleResolution.UnknownTarget -> {
                Log.w(TAG, "toggle $target: src=$src state=$state -> refused (unknown state)")
                DispatchResult(false, lc.getString(R.string.toggle_state_unknown, targetName))
            }
        }
    }

    /** Snapshot field each toggle target reads its current state from. The steering heat state
     *  is not in the snapshot: it is read through the daemon, like sentry. */
    private suspend fun toggleState(target: String, live: DiParsData?): Int? = when (target) {
        TOGGLE_TRUNK -> live?.trunk
        TOGGLE_FRONT_TRUNK -> live?.frontTrunk
        TOGGLE_SUNROOF -> live?.sunroof
        TOGGLE_LOCKS -> live?.lockFL
        TOGGLE_HAZARD -> live?.turnSignal
        TOGGLE_CLIMATE -> live?.acStatus
        TOGGLE_SEAT_HEAT_DRIVER -> seatHeatToggleState(SeatGroup.DRIVER_HEAT, live?.seatHeatDriver)
        TOGGLE_SEAT_HEAT_PASSENGER -> seatHeatToggleState(SeatGroup.PASSENGER_HEAT, live?.seatHeatPassenger)
        TOGGLE_SEAT_VENT_DRIVER -> live?.seatVentDriver
        TOGGLE_SEAT_VENT_PASSENGER -> live?.seatVentPassenger
        TOGGLE_STEERING_HEAT -> helper.read(WriteAllowlist.STEERING_HEAT_STATE_DEV, WriteAllowlist.STEERING_HEAT_STATE_FID)?.toInt()
        else -> null
    }

    /**
     * Front seat heat state for toggle (#441): on FALLBACK cars dev=1000 snapshot fields stay 0,
     * so read the platform dev=1023 state fid (1=off, 2..6=on -> 0 / 1..5). If the read fails or
     * the platform is unknown, fall back to [snapshotValue]. PRIMARY cars read [snapshotValue] only.
     */
    private suspend fun seatHeatToggleState(group: SeatGroup, snapshotValue: Int?): Int? {
        val winner = runCatching {
            SeatChannelStorePrefs(context.getSharedPreferences("seat_channel", Context.MODE_PRIVATE)).winner()
        }.getOrDefault(SeatChannel.UNKNOWN)
        if (winner != SeatChannel.FALLBACK) return snapshotValue
        val fid = FrontSeatHeatState.stateFid(FidCatalogManager.readCachedCatalog(context), group)
            ?: return snapshotValue
        val state = try {
            helper.read(FrontSeatHeatState.READ_DEV, fid)?.toInt()?.let(SentinelDecoder::decodeInt)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return when {
            state == 1 -> 0
            state != null && state in 2..6 -> state - 1
            else -> snapshotValue
        }
    }

    /**
     * Cluster target: the projection state is its own live reading (the manager's current mode),
     * so the snapshot only rides along for the gates of the resolved action.
     */
    private suspend fun dispatchClusterToggle(
        action: ActionDef,
        live: DiParsData?,
        src: String,
    ): DispatchResult {
        val mode = clusterVoiceControl.projectionMode()
        val payload = if (mode == ClusterMode.FULLSCREEN) "0" else "1"
        Log.i(TAG, "toggle $TOGGLE_CLUSTER: src=$src state=$mode -> cluster_projection $payload")
        return dispatch(
            action.copy(command = "cluster_projection", kind = "cluster_projection", payload = payload),
            live,
        )
    }

    /**
     * Sentry target: the state lives in Settings.Global, not in the vehicle snapshot, so it is
     * read back through the same daemon channel the write goes through. 1 = armed -> turn it
     * off, anything else -> turn it on. An unreadable state is never guessed.
     */
    private suspend fun dispatchSentryToggle(action: ActionDef, live: DiParsData?): DispatchResult {
        val lc = context.appLocalizedContext()
        val state = helper.getGlobalSetting(SENTRY_SETTING_KEY)
        if (state == null) {
            Log.w(TAG, "toggle $TOGGLE_SENTRY live=null -> refused (unknown state)")
            val name = lc.getString(R.string.toggle_target_sentry)
            return DispatchResult(false, lc.getString(R.string.toggle_state_unknown, name))
        }
        val payload = if (state == 1) "0" else "1"
        Log.i(TAG, "toggle $TOGGLE_SENTRY live=$state -> $payload")
        return dispatch(action.copy(command = "sentry", kind = "sentry", payload = payload), live)
    }

    /** "speak": say the payload text verbatim via the voice coordinator (orb + duck + TTS). */
    private suspend fun dispatchSpeak(action: ActionDef): DispatchResult {
        val text = parsePayload(action.payload)?.optString("text")?.trim().orEmpty()
        if (text.isEmpty()) return DispatchResult(false, appStrings.get(R.string.dispatch_speak_text_missing))
        return voiceActions.get().speak(text)
    }

    /** "agent_query": run the payload prompt through an isolated agent turn, speak the answer. */
    private suspend fun dispatchAgentQuery(action: ActionDef): DispatchResult {
        val prompt = parsePayload(action.payload)?.optString("prompt")?.trim().orEmpty()
        if (prompt.isEmpty()) return DispatchResult(false, appStrings.get(R.string.dispatch_agent_query_prompt_missing))
        return voiceActions.get().agentQuery(prompt)
    }

    /**
     * "split_screen": launch two apps in freeform split layout via SplitSessionManager.
     * Payload: {"narrow":"<pkg>","wide":"<pkg>","side":"left"|"right"}.
     * No speed/safety gate — split is not a dangerous action.
     */
    private suspend fun dispatchSplitScreen(action: ActionDef): DispatchResult {
        val json = parsePayload(action.payload)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_payload_missing))
        val narrow = json.optString("narrow").takeIf(String::isNotBlank)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_split_narrow_missing))
        val wide = json.optString("wide").takeIf(String::isNotBlank)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_split_wide_missing))
        val side = when (json.optString("side")) {
            "left" -> SplitSide.LEFT
            "right" -> SplitSide.RIGHT
            else -> return DispatchResult(false, appStrings.get(R.string.dispatch_split_invalid_side))
        }
        return when (splitSessionManager.start(SplitPair(narrow, wide, side))) {
            SplitStartResult.OK -> DispatchResult(true)
            SplitStartResult.FREEFORM_UNAVAILABLE ->
                DispatchResult(false, freeformUnavailableHint())
            SplitStartResult.LAUNCH_FAILED ->
                DispatchResult(false, appStrings.get(R.string.split_launch_failed))
            SplitStartResult.DISABLED ->
                DispatchResult(false, appStrings.get(R.string.split_feature_disabled))
        }
    }

    /**
     * "split_screen_close": end the split session. No payload, no speed gate.
     * Idempotent — an absent session already IS the requested end state, and
     * exit() is a no-op there, so this reports success either way.
     */
    private suspend fun dispatchSplitScreenClose(): DispatchResult {
        splitSessionManager.exit()
        return DispatchResult(true)
    }

    /**
     * "split_screen_toggle": session running → exit, otherwise restore the last pair.
     * No payload, no speed gate. The first-pair picker is deliberately NOT opened from
     * automation (a rule fires without anyone waiting to answer a dialog), so a pair
     * that was never saved is a plain failure.
     */
    private suspend fun dispatchSplitScreenToggle(): DispatchResult {
        if (splitSessionManager.state.value is SplitSessionState.Active) {
            splitSessionManager.exit()
            return DispatchResult(true)
        }
        return when (splitSessionManager.startLastPair()) {
            null -> DispatchResult(false, appStrings.get(R.string.dispatch_split_pair_not_saved))
            SplitStartResult.OK -> DispatchResult(true)
            SplitStartResult.FREEFORM_UNAVAILABLE ->
                DispatchResult(false, freeformUnavailableHint())
            SplitStartResult.LAUNCH_FAILED ->
                DispatchResult(false, appStrings.get(R.string.split_launch_failed))
            SplitStartResult.DISABLED ->
                DispatchResult(false, appStrings.get(R.string.split_feature_disabled))
        }
    }

    /**
     * Hint for FREEFORM_UNAVAILABLE: on firmwares proven to ignore the freeform flag (#139)
     * a reboot never helps, so promising one would be a lie.
     */
    private fun freeformUnavailableHint(): String = appStrings.get(
        if (splitSessionManager.freeformUnsupported()) R.string.split_freeform_unsupported_hint
        else R.string.split_freeform_reboot_hint
    )

    private suspend fun dispatchDelay(action: ActionDef): DispatchResult {
        val ms = action.payload?.toLongOrNull()
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_delay_missing))
        if (ms < 0 || ms > MAX_DELAY_MS) {
            return DispatchResult(false, appStrings.get(R.string.dispatch_delay_out_of_range, MAX_DELAY_MS))
        }
        kotlinx.coroutines.delay(ms)
        return DispatchResult(true)
    }

    // --- media volume (standard AudioManager, no autoservice) ---

    private fun setMediaVolume(action: ActionDef): DispatchResult {
        val payload = action.payload ?: return DispatchResult(false, appStrings.get(R.string.dispatch_volume_missing))
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_audio_unavailable))
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        // During a voice-session duck the stream sits at the near-zero duck level: "+N"/"-N"
        // must step from the volume the user actually perceives (the pending restore value),
        // and the result must survive the session's teardown restore (volume revert bug).
        val current = audioCapture.pendingRestoreVolume()
            ?: am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return when (val op = resolveVolumeOp(payload, current, max)) {
            is VolumeOp.SetTo -> {
                // Set + restore-target registration must be one atomic step against the
                // session teardown - AudioCapture.applyExplicitVolume holds the duck lock.
                audioCapture.applyExplicitVolume(op.level)
                DispatchResult(true)
            }
            VolumeOp.Mute -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                DispatchResult(true)
            }
            VolumeOp.Unmute -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                DispatchResult(true)
            }
            VolumeOp.Invalid -> DispatchResult(false, appStrings.get(R.string.dispatch_volume_invalid, payload))
        }
    }

    // --- param (native autoservice via VehicleApi) ---

    /**
     * Full safety gate for a raw vehicle [command] on any path that writes through [vehicleApi]
     * (rule steps, manual editor test, Alice remote polling). Speed-gated commands read speed
     * fresh from the car right now (never a cached poll snapshot) and fail closed when the read
     * fails or times out; front and rear trunk open additionally read fresh gear and require Park (1).
     */
    suspend fun gateCommand(command: String): BlockReason? {
        if (BLOCKED_PATTERNS.any { command.contains(it) }) return BlockReason.Forbidden
        if (isFrontTrunkOpenCommand(command)) {
            val speed = gateSpeed(command)
            if (speed == null || speed > 0) return frontTrunkGateBlockReason(command, speed, gear = null)
            return frontTrunkGateBlockReason(command, speed, gateGear(command))
        }
        if (isRearTrunkOpenCommand(command)) {
            val speed = gateSpeed(command)
            if (speed == null || speed > 0) return rearTrunkGateBlockReason(command, speed, gear = null)
            return rearTrunkGateBlockReason(command, speed, gateGear(command))
        }
        return if (isSpeedGated(command)) speedOnlyBlockReason(command, gateSpeed(command))
        else speedOnlyBlockReason(command, null)
    }

    private suspend fun dispatchParam(action: ActionDef): DispatchResult {
        val blockReason = gateCommand(action.command)
        if (blockReason != null) {
            Log.w(TAG, "Blocked '${action.command}': $blockReason")
            return DispatchResult(false, blockReason.toText(context), errorCode = blockReason.errorCode)
        }
        val result = vehicleApi.dispatch(action.command)
        val success = result.isSuccess
        // A seat step the driver asked for is the one a later «toggle» brings back.
        if (success) seatLevelMemory.remember(action.command)
        val err = result.exceptionOrNull()
        val reason = if (!success) paramFailureReason(err, appStrings) else null
        val errorCode = if (!success) paramFailureErrorCode(err) else null
        if (!success) Log.w(TAG, "param '${action.command}' failed: ${err?.message}")
        return DispatchResult(success, reason, errorCode = errorCode)
    }

    /** Direct fresh gear read (1=Park) through the daemon; cancellation-safe, never uses cached snapshots. */
    private suspend fun gateGear(command: String): Int? {
        val direct = runCatching { readGearNow() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
        Log.i(TAG, "gate gear '$command': source=daemon direct=$direct -> ${direct ?: "unknown"}")
        return direct
    }

    /**
     * The speed a speed-gated step is decided on: a direct read, else unknown (the gate then
     * refuses). No poll fallback: the poll truncates the speed (0.8 km/h reads 0) and a zero a
     * few seconds old does not prove the car is standing now (review 2026-09-27). Never the
     * snapshot the caller passed in: a rule hands every step the one taken when it fired, which
     * after a delay or a confirm window can say 0 km/h while the car is already moving.
     */
    private suspend fun gateSpeed(command: String): Int? {
        val direct = runCatching { readSpeedNow() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
        Log.i(TAG, "gate speed '$command': source=daemon direct=$direct -> ${direct ?: "unknown"}")
        return direct
    }

    /** A failed [VehicleApi] write in the app language, the same text a rule step reports. */
    fun vehicleFailureReason(err: Throwable): String = paramFailureReason(err, appStrings)

    // --- notifications (user-visible) ---

    private suspend fun showNotification(action: ActionDef): DispatchResult {
        val payload = parsePayload(action.payload)
        val title = payload?.optString("title")?.takeIf(String::isNotBlank) ?: action.displayName
        val text = payload?.optString("text") ?: ""

        if (com.bydmate.app.ui.overlay.OverlayNotificationManager.canShow(context)) {
            val shown = com.bydmate.app.ui.overlay.OverlayNotificationManager.show(context, title, text)
            if (shown) return DispatchResult(true)
        }

        // Fallback: status-bar notification on the silent channel — the audible chime is a
        // per-rule setting played once at rule fire by AutomationEngine, not per notification.
        val notif = NotificationCompat.Builder(context, CHANNEL_SILENT_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        val id = notifCounter.incrementAndGet()
        nm().notify(id, notif)
        return DispatchResult(true)
    }

    private fun createUserChannels() {
        val silent = NotificationChannel(
            CHANNEL_SILENT_ID,
            appStrings.get(R.string.notif_channel_auto_silent_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            description = appStrings.get(R.string.notif_channel_auto_silent_desc)
        }
        val sound = NotificationChannel(
            CHANNEL_SOUND_ID,
            appStrings.get(R.string.notif_channel_auto_sound_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = appStrings.get(R.string.notif_channel_auto_sound_desc)
        }
        val manager = nm()
        manager.createNotificationChannel(silent)
        manager.createNotificationChannel(sound)
    }

    // --- external activities ---

    private suspend fun launchApp(action: ActionDef): DispatchResult {
        val payload = parsePayload(action.payload)
        val pkg = payload?.optString("packageName")?.takeIf(String::isNotBlank)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_package_missing))
        if (context.packageManager.getLaunchIntentForPackage(pkg) == null) {
            return DispatchResult(false, appStrings.get(R.string.dispatch_app_not_installed, pkg))
        }
        // Authoritative launch via the shell-uid daemon (am start): a startActivity from
        // this @ApplicationContext can lose the foreground race when BYDMate is on top
        // (e.g. a voice session started from the Settings screen), so the launched app
        // would snap back behind us. Fall back to startActivity only when the daemon is
        // unreachable.
        if (helper.launchApp(pkg)) {
            maybeMinimize(payload)
            return DispatchResult(true)
        }
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val result = tryStartActivity(intent, "app_launch:$pkg")
        if (result.success) maybeMinimize(payload)
        return result
    }

    /**
     * Force-stop through the shell-uid daemon (#280). Only an app with a launcher entry is
     * closed, never BYDMate itself, and the package is checked again here because a shared
     * rule or the agent can carry any string.
     */
    private suspend fun closeApp(action: ActionDef): DispatchResult {
        val pkg = parsePayload(action.payload)?.optString("packageName")?.takeIf(String::isNotBlank)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_package_missing))
        val refusal = when {
            pkg == context.packageName -> appStrings.get(R.string.dispatch_app_close_self)
            context.packageManager.getLaunchIntentForPackage(pkg) == null ->
                appStrings.get(R.string.dispatch_app_not_installed, pkg)
            !helper.isAlive() -> appStrings.get(R.string.dispatch_cluster_daemon_restarting)
            else -> null
        }
        if (refusal != null) {
            Log.w(TAG, "app close refused: $pkg ($refusal)")
            return DispatchResult(false, refusal)
        }
        val ok = helper.forceStop(pkg)
        Log.i(TAG, "app close: $pkg ok=$ok")
        return if (ok) DispatchResult(true)
        else DispatchResult(false, appStrings.get(R.string.dispatch_app_close_failed, pkg))
    }

    private suspend fun dial(action: ActionDef): DispatchResult {
        val payload = parsePayload(action.payload)
        val phone = payload?.optString("phone")?.takeIf(String::isNotBlank)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_phone_missing))
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val result = tryStartActivity(intent, "dial:$phone")
        if (result.success && payload.optBoolean("autoDial", false)) {
            kotlinx.coroutines.delay(AUTO_DIAL_DELAY_MS)
            val press = Intent(BT_CALL_ACTION_DIAL_HANGUP).apply {
                setPackage(BT_CALL_PACKAGE)
                putExtra("keycode", BT_CALL_KEYCODE_DIAL)
            }
            try {
                context.sendBroadcast(press)
            } catch (e: Exception) {
                Log.w(TAG, "autoDial broadcast failed: ${e.javaClass.simpleName}")
            }
        }
        return result
    }

    /**
     * Route dispatch. Two things happen around the intent itself (wave 2026-09-16):
     *
     * - with a split session standing, the firmware would answer the launch with startFullWindow
     *   and the Navigator would lose the route — so the split is ended, the route is built, and
     *   the pair is restarted. See [NavigateSplitFlow].
     * - `go` = the driver said «поехали», not «построй маршрут»: then «Поехали» on the route
     *   preview is pressed for him.
     */
    private suspend fun navigate(action: ActionDef): DispatchResult {
        val payload = parsePayload(action.payload)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_payload_missing))
        val shortcut = payload.optString("shortcut").takeIf(String::isNotBlank)
        // Explicit app="maps" targets Maps itself (#200) and is not a settings choice: it never
        // walks the navigator chain, so an uninstalled default navigator does not block it.
        val resolved = if (isMapsRequest(payload)) ResolvedNavigator(RouteNavigatorUris.MAPS, null)
        else resolveNavigator()
        // No known navigator installed at all: honest refusal before the split is torn down
        // for nothing. The chain (Maps.me last, 2026-12) guarantees a navigator otherwise.
        if (resolved.navigator == null) {
            return DispatchResult(false, resolved.reason ?: appStrings.get(R.string.dispatch_navigator_missing))
        }
        val flow = NavigateSplitFlow(object : NavigateSplitFlow.Env {
            override fun activeSplitPair(): SplitPair? =
                (splitSessionManager.state.value as? SplitSessionState.Active)?.pair

            override suspend fun exitSplit(): Boolean {
                splitSessionManager.exit()
                return splitSessionManager.state.value !is SplitSessionState.Active
            }

            override suspend fun restoreSplit(pair: SplitPair): String? =
                when (splitSessionManager.start(pair)) {
                    SplitStartResult.OK -> null
                    SplitStartResult.FREEFORM_UNAVAILABLE -> freeformUnavailableHint()
                    SplitStartResult.LAUNCH_FAILED -> appStrings.get(R.string.split_launch_failed)
                    SplitStartResult.DISABLED -> appStrings.get(R.string.split_feature_disabled)
                }

            override suspend fun sendIntent(): DispatchResult = try {
                sendNavigateIntent(payload, shortcut, resolved)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // Class name only in logs (message may include coordinates); clear localized text
                // for the agent so DiLink ActivityStarter aborts after split exit can retry cleanly.
                Log.w(TAG, "navigate startActivity failed: ${e.javaClass.simpleName}")
                DispatchResult(
                    false,
                    appStrings.get(R.string.dispatch_navigate_start_failed),
                    errorCode = "failed",
                )
            }

            override fun a11yConnected(): Boolean =
                com.bydmate.app.cluster.SteeringWheelKeyService.isConnected

            val a11yPackages = if (shortcut != null && resolved.navigator == RouteNavigatorUris.DGIS) {
                NavPackages.YANDEX_NAVI
            } else {
                RouteNavigatorUris.packagesOf(resolved.navigator).toSet()
            }

            override fun goButtonVisible(): Boolean =
                withNavigatorRoot(a11yPackages) {
                    com.bydmate.app.media.NaviGoButton.visible(it, NaviGoButton.textsFor(resolved.navigator))
                } ?: false

            override fun clickGo(): Boolean =
                withNavigatorRoot(a11yPackages) {
                    com.bydmate.app.media.NaviGoButton.click(it, NaviGoButton.textsFor(resolved.navigator))
                } ?: false

            override fun dialogStep(canAccept: Boolean): NavigatorDialogStep {
                if (resolved.navigator != RouteNavigatorUris.MAPSME) return NavigatorDialogStep.NONE
                return withNavigatorRoot(NavPackages.ORGANIC_MAPS) { root ->
                    when {
                        canAccept && NaviGoButton.acceptDialog(root) -> NavigatorDialogStep.ACCEPTED
                        NaviGoButton.dialogVisible(root) -> NavigatorDialogStep.BLOCKED
                        else -> NavigatorDialogStep.NONE
                    }
                } ?: NavigatorDialogStep.NONE
            }

            override suspend fun wait(ms: Long) = delay(ms)

            // The split session's own transitions are journalled by SplitSessionManager; this
            // is the navigate side of the story and lives in the log with the other dispatches.
            override fun log(line: String) {
                Log.i(TAG, line)
            }

            override fun text(id: Int, vararg args: Any): String = appStrings.get(id, *args)
        })
        return flow.run(
            go = autoGoRequested(payload),
            autoGoSupported = autoGoSupported(payload),
            expectDialogs = resolved.navigator == RouteNavigatorUris.MAPSME,
        )
    }

    /**
     * Whether [navigate] can find and press the start button for [payload] on this head unit.
     * Only the Yandex Navigator ROUTE ends on a «Поехали» screen and the Organic Maps route
     * screen carries its own «Начать»/"Start" button (the Google Maps.me builds open the point
     * only — the driver builds the route himself): show-only drops a pin, search opens a result
     * list, and 2GIS has no such node at all. Maps is excluded too, whether by app="maps" or
     * as the settings default (#200, willOpenMaps): the a11y read looks at the Navigator's
     * window, not Maps' - including for the Home/Work shortcut, which now can land on Maps.
     * The navigator is the one the chain resolved to (Maps.me last, 2026-12), so a choice that
     * is not installed gives the resolved app's answer, not the chosen one's.
     */
    fun autoGoSupported(payload: JSONObject): Boolean =
        !payload.optBoolean("show", false) && payload.optString("query").isBlank() && !willOpenMaps(payload) &&
            when (resolveNavigator().navigator) {
                RouteNavigatorUris.YANDEX -> true
                // Only Organic Maps takes the route link and lands on its start button; the
                // Google builds open the point, and the Home/Work shortcut refuses anyway.
                RouteNavigatorUris.MAPSME -> payload.optString("shortcut").isBlank() &&
                    RouteNavigatorUris.supportsMapsmeDialect(
                        RouteNavigatorUris.firstInstalledPackage(RouteNavigatorUris.MAPSME, ::isPackageInstalled),
                    )
                // Waze's favorite link starts the route itself; 2GIS Home/Work falls back to Yandex
                // Navigator when Yandex is installed (legacy behavior preserved).
                RouteNavigatorUris.WAZE -> false
                null -> false
                else -> payload.optString("shortcut").isNotBlank() &&
                    RouteNavigatorUris.packagesOf(RouteNavigatorUris.YANDEX).any(::isPackageInstalled)
            }

    /** Whether [navigate] will press «Поехали» itself for [payload]: asked for, and possible here. */
    fun autoGoWillRun(payload: JSONObject): Boolean = autoGoRequested(payload) && autoGoSupported(payload)

    /**
     * Runs [block] on the target navigate app's a11y window — scoped to [packages] so another
     * navigator sitting in the background never interferes — and recycles the node afterwards.
     */
    private fun <T> withNavigatorRoot(
        packages: Set<String>,
        block: (android.view.accessibility.AccessibilityNodeInfo) -> T,
    ): T? {
        val root = com.bydmate.app.cluster.SteeringWheelKeyService.instance
            ?.findNavigatorRoot(packages)
            ?: return null
        return try {
            block(root)
        } finally {
            @Suppress("DEPRECATION") runCatching { root.recycle() }
        }
    }

    /** The navigator the chain resolved to plus the localized reason when the choice was missing. */
    private data class ResolvedNavigator(val navigator: String?, val reason: String?)

    /**
     * Which map app routes go to after the one shared chain ([RouteNavigatorUris.resolve]): the
     * chosen app, else the first installed known navigator in the UI order — Maps.me last
     * (2026-12) — so a car without any Yandex app still navigates. [ResolvedNavigator.reason]
     * carries the localized fallback notice, or the honest none-installed error
     * (navigator == null), replacing the old per-app fallback strings (#190, #200, #305).
     */
    private fun resolveNavigator(): ResolvedNavigator {
        val chosen = context.getSharedPreferences(RouteNavigatorUris.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, null)
        val (resolved, requested) = RouteNavigatorUris.resolve(chosen, ::isPackageInstalled)
        Log.i(TAG, "navigate: chosen=${RouteNavigatorUris.normalize(chosen)} resolved=$resolved")
        return when {
            resolved == null -> ResolvedNavigator(null, appStrings.get(R.string.dispatch_navigator_missing))
            requested != null -> ResolvedNavigator(
                resolved,
                appStrings.get(R.string.dispatch_navigator_fallback, navigatorName(requested), navigatorName(resolved)),
            )
            else -> ResolvedNavigator(resolved, null)
        }
    }

    /** Localized display name of a navigator id — the settings labels double as it. */
    private fun navigatorName(id: String): String = when (id) {
        RouteNavigatorUris.DGIS -> appStrings.get(R.string.settings_route_navigator_dgis)
        RouteNavigatorUris.MAPS -> appStrings.get(R.string.settings_route_navigator_maps)
        RouteNavigatorUris.WAZE -> appStrings.get(R.string.settings_route_navigator_waze)
        // The family label matches the settings chip: Organic Maps resolves first inside it.
        RouteNavigatorUris.MAPSME -> appStrings.get(R.string.settings_route_navigator_organic_maps_mapsme)
        else -> appStrings.get(R.string.settings_route_navigator_yandex)
    }

    private fun sendNavigateIntent(payload: JSONObject, shortcut: String?, resolved: ResolvedNavigator): DispatchResult {
        // #190/#200/#305 + Maps.me (2026-12): the chain already picked the app and produced the
        // fallback notice, if any; [navigate] refused early when nothing at all is installed.
        val navigator = requireNotNull(resolved.navigator)
        val fallbackReason = resolved.reason
        // app="maps" (voice: «…в Яндекс Картах») or Maps as the settings default mirror the
        // whole command set, Home/Work shortcut included, into Yandex Maps.
        if (isMapsRequest(payload) || navigator == RouteNavigatorUris.MAPS) {
            return navigateMaps(payload, shortcut, if (isMapsRequest(payload)) null else fallbackReason)
        }
        // Maps.me speaks its own mapsme:// dialect: strict parameter order, package-pinned intent.
        if (navigator == RouteNavigatorUris.MAPSME) {
            return navigateMapsme(payload, shortcut, fallbackReason)
        }
        if (shortcut != null) return sendNavigateShortcut(navigator, shortcut, fallbackReason)
        // Free-text destination: open the map search (route needs coordinates,
        // which the agent does not have for arbitrary addresses).
        val query = payload.optString("query").takeIf(String::isNotBlank)
        if (query != null) {
            return startNavigate(
                navigator, RouteNavigatorUris.MODE_SEARCH,
                RouteNavigatorUris.search(navigator, query),
                "navigate_search:$query", fallbackReason,
            )
        }
        val lat = payload.optDouble("lat", Double.NaN)
        val lon = payload.optDouble("lon", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return DispatchResult(false, appStrings.get(R.string.dispatch_coords_missing))
        return sendNavigatePoint(navigator, payload, lat, lon, fallbackReason)
    }

    /** Home/Work for the navigators that resolve by the chain (Maps and Maps.me branched off earlier). */
    private fun sendNavigateShortcut(navigator: String, shortcut: String, fallbackReason: String?): DispatchResult {
        if (shortcut != "home" && shortcut != "work") {
            return DispatchResult(false, appStrings.get(R.string.dispatch_shortcut_unknown, shortcut))
        }
        // #334: Waze has its own saved Home/Work; the chain resolved here means it is installed.
        if (navigator == RouteNavigatorUris.WAZE) {
            return startNavigate(
                navigator, RouteNavigatorUris.MODE_ROUTE, RouteNavigatorUris.wazeFavorite(shortcut),
                "navigate_shortcut:$shortcut", fallbackReason,
            )
        }
        // 2GIS has no saved Home/Work of its own: keep falling back to Yandex Navigator's
        // shortcut when Yandex Navigator is installed (fleet behavior before PR #600), and
        // refuse honestly naming BYDMate Places only when Yandex Navigator is absent.
        if (navigator != RouteNavigatorUris.YANDEX &&
            RouteNavigatorUris.packagesOf(RouteNavigatorUris.YANDEX).none(::isPackageInstalled)
        ) {
            return DispatchResult(
                false,
                appStrings.get(R.string.dispatch_shortcut_unsupported, navigatorName(navigator)),
            )
        }
        // Navigator's own saved Home/Work: exported shortcut actions on its MapActivity
        // resolve the address internally, so no coordinates are needed. Undocumented
        // (launcher-shortcut contract); tryStartActivity degrades to a clear error if
        // a Navigator update drops them.
        val intentAction = if (shortcut == "home") {
            "ru.yandex.yandexmaps.action.ROUTE_TO_HOME_SHORTCUT"
        } else {
            "ru.yandex.yandexmaps.action.ROUTE_TO_WORK_SHORTCUT"
        }
        val intent = Intent(intentAction)
            .setPackage(NAVI_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val result = tryStartActivity(intent, "navigate_shortcut:$shortcut")
        val effectiveFallback = fallbackReason ?: if (navigator != RouteNavigatorUris.YANDEX) {
            appStrings.get(
                R.string.dispatch_navigator_shortcut_fallback,
                navigatorName(navigator),
                navigatorName(RouteNavigatorUris.YANDEX),
            )
        } else null
        return result.withFallbackNote(effectiveFallback)
    }

    /** Show-only pin ("где находится X") or the car route to [lat],[lon]. */
    private fun sendNavigatePoint(
        navigator: String, payload: JSONObject, lat: Double, lon: Double, fallbackReason: String?,
    ): DispatchResult {
        if (payload.optBoolean("show", false)) {
            val desc = payload.optString("label").takeIf(String::isNotBlank)
            return startNavigate(
                navigator, RouteNavigatorUris.MODE_SHOW,
                RouteNavigatorUris.showPoint(navigator, lat, lon, desc),
                "navigate_show:$lat,$lon", fallbackReason,
            )
        }
        return startNavigate(
            navigator, RouteNavigatorUris.MODE_ROUTE,
            RouteNavigatorUris.route(navigator, lat, lon),
            "navigate:$lat,$lon", fallbackReason,
        )
    }

    /** Per-command target of a navigate payload: Maps only when the driver named it. */
    private fun isMapsRequest(payload: JSONObject): Boolean =
        payload.optString("app").trim().equals(RouteNavigatorUris.MAPS, ignoreCase = true)

    /**
     * Whether [navigate]/[sendNavigateIntent] will land on Yandex Maps for this payload, either
     * because it named `app="maps"` or because that is the settings default (#200), Home/Work
     * shortcut included — used by [com.bydmate.app.agent.AgentTools] to pick the right
     * foreground-verification app. Mirrors [sendNavigateIntent]'s own routing exactly.
     */
    fun willOpenMaps(payload: JSONObject): Boolean =
        isMapsRequest(payload) || resolveNavigator().navigator == RouteNavigatorUris.MAPS

    /**
     * The package [startNavigate] will pin the intent to for this payload (#305): 2GIS or Waze
     * chosen and installed, or Maps.me (2026-12) resolved by the chain — its intent is always
     * pinned, whichever of its packages is on the car. Null when the route goes to Maps, to
     * Yandex Navigator (chosen or as the fallback), or to the Home/Work shortcut, which opens
     * Yandex Navigator's own action. Mirrors [sendNavigateIntent]'s routing exactly, like
     * [willOpenMaps].
     */
    fun willOpenPinned(payload: JSONObject): String? {
        if (isMapsRequest(payload)) return null
        val navigator = resolveNavigator().navigator ?: return null
        if (payload.optString("shortcut").isNotBlank() && navigator != RouteNavigatorUris.WAZE) return null
        return when (navigator) {
            RouteNavigatorUris.DGIS, RouteNavigatorUris.WAZE -> RouteNavigatorUris.packageOf(navigator)
            RouteNavigatorUris.MAPSME -> RouteNavigatorUris.firstInstalledPackage(navigator, ::isPackageInstalled)
            else -> null
        }
    }

    /**
     * The app="maps" mirror of [sendNavigateIntent] on Yandex Maps' own yandexmaps:// dialect
     * (#200, from a user patch). URI intents are not package-pinned — the scheme resolves to
     * whichever store variant of Maps is installed.
     */
    private fun navigateMaps(
        payload: JSONObject,
        shortcut: String?,
        fallbackReason: String? = null,
    ): DispatchResult {
        // Home/Work: the shortcut actions carry the yandexmaps prefix even in the Navigator
        // (shared engine), so Maps plausibly exports them too — try each store variant, then
        // fall through to the honest "save a BYDMate Place" advice.
        if (shortcut != null) {
            val intentAction = when (shortcut) {
                "home" -> "ru.yandex.yandexmaps.action.ROUTE_TO_HOME_SHORTCUT"
                "work" -> "ru.yandex.yandexmaps.action.ROUTE_TO_WORK_SHORTCUT"
                else -> return DispatchResult(false, appStrings.get(R.string.dispatch_shortcut_unknown, shortcut))
            }
            var failure: DispatchResult? = null
            for (pkg in NavPackages.YANDEX_MAPS) {
                Log.i(TAG, "navigate app=maps kind=shortcut target=$shortcut pkg=$pkg")
                val intent = Intent(intentAction).setPackage(pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val result = tryStartActivity(intent, "navigate_maps_shortcut:$shortcut")
                if (result.success) return result.withFallbackNote(fallbackReason)
                failure = result
            }
            Log.w(TAG, "navigate app=maps kind=shortcut target=$shortcut -> no package accepted it")
            return DispatchResult(false, appStrings.get(R.string.navigate_maps_shortcut_failed))
        }
        // Free-text destination: Maps opens its own search, since the agent has no coordinates
        // for an arbitrary street-level address.
        val query = payload.optString("query").takeIf(String::isNotBlank)
        if (query != null) return startMapsIntent(
            RouteNavigatorUris.MODE_SEARCH, RouteNavigatorUris.mapsSearch(query),
            "navigate_maps_search:$query", fallbackReason,
        )
        val lat = payload.optDouble("lat", Double.NaN)
        val lon = payload.optDouble("lon", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return DispatchResult(false, appStrings.get(R.string.dispatch_coords_missing))
        if (payload.optBoolean("show", false)) {
            val desc = payload.optString("label").takeIf(String::isNotBlank)
            return startMapsIntent(
                RouteNavigatorUris.MODE_SHOW, RouteNavigatorUris.mapsShowPoint(lat, lon),
                "navigate_maps_show:$lat,$lon" + (desc?.let { " ($it)" } ?: ""), fallbackReason,
            )
        }
        return startMapsIntent(
            RouteNavigatorUris.MODE_ROUTE, RouteNavigatorUris.mapsRoute(lat, lon),
            "navigate_maps:$lat,$lon", fallbackReason,
        )
    }

    /** [startNavigate] for the Maps dialect: no package pin, attaches [fallbackReason] when Maps was a fallback. */
    private fun startMapsIntent(
        mode: String,
        uri: String,
        label: String,
        fallbackReason: String? = null,
    ): DispatchResult {
        Log.i(TAG, "navigate app=maps kind=$mode uri=${LinkRedaction.forLog(uri)}")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val result = tryStartActivity(intent, label)
        Log.i(TAG, "navigate app=maps intent sent label=${LinkRedaction.forLog(label)} ok=${result.success}" +
            (result.reason?.let { " reason=$it" } ?: ""))
        return result.withFallbackNote(fallbackReason)
    }

    /**
     * The Maps.me mirror of [navigateMaps] (2026-12), dialect by the pinned package
     * ([RouteNavigatorUris.supportsMapsmeDialect]): Organic Maps takes the strict five-parameter
     * mapsme:// route link — it carries the car's own position (sll), so without a GPS point
     * the route refuses honestly — and the geo: text search. The Google builds (v18.1.3)
     * dropped custom schemes entirely: pins ride geo:, the destination point opens and the
     * driver builds the route with the button (the success reason says so), while the text
     * search is dead there (verified live 2026-12-23) — honest refusal. Home/Work has no
     * shortcut contract in the family: the working way on this car is a BYDMate Place, which
     * the agent already routes by coordinates.
     */
    private fun navigateMapsme(payload: JSONObject, shortcut: String?, fallbackReason: String?): DispatchResult {
        if (shortcut != null) {
            return DispatchResult(
                false,
                appStrings.get(R.string.dispatch_shortcut_unsupported, navigatorName(RouteNavigatorUris.MAPSME)),
            )
        }
        val query = payload.optString("query").takeIf(String::isNotBlank)
        val lat = payload.optDouble("lat", Double.NaN)
        val lon = payload.optDouble("lon", Double.NaN)
        if (query == null && (lat.isNaN() || lon.isNaN())) {
            return DispatchResult(false, appStrings.get(R.string.dispatch_coords_missing))
        }
        // A pin needs coordinates (not a bare query) and needs no "from me".
        if (payload.optBoolean("show", false)) {
            if (lat.isNaN() || lon.isNaN()) {
                return DispatchResult(false, appStrings.get(R.string.dispatch_coords_missing))
            }
            val desc = payload.optString("label").takeIf(String::isNotBlank)
            return startNavigate(
                RouteNavigatorUris.MAPSME, RouteNavigatorUris.MODE_SHOW,
                RouteNavigatorUris.mapsmePoint(lat, lon, desc),
                "navigate_show:$lat,$lon", fallbackReason,
            )
        }
        // Search and route are dialect-dependent: the Google build speaks geo: only, and its
        // geo: text search is dead too (verified live 2026-12-23: both raw and percent-encoded
        // Cyrillic just open the map) — only Organic Maps can search from outside.
        val usesMapsmeRoute = RouteNavigatorUris.supportsMapsmeDialect(
            RouteNavigatorUris.firstInstalledPackage(RouteNavigatorUris.MAPSME, ::isPackageInstalled),
        )
        if (query != null) {
            if (!usesMapsmeRoute) {
                return DispatchResult(false, appStrings.get(R.string.dispatch_mapsme_search_unsupported))
            }
            return startNavigate(
                RouteNavigatorUris.MAPSME, RouteNavigatorUris.MODE_SEARCH,
                RouteNavigatorUris.mapsmeSearch(query),
                "navigate_search:$query", fallbackReason,
            )
        }
        val uri = if (usesMapsmeRoute) {
            val (fromLat, fromLon) = currentGpsPoint()
                ?: return DispatchResult(false, appStrings.get(R.string.dispatch_navigate_mapsme_no_gps))
            RouteNavigatorUris.mapsmeRoute(lat, lon, fromLat, fromLon)
        } else {
            RouteNavigatorUris.mapsmePoint(lat, lon, null)
        }
        val result = startNavigate(
            RouteNavigatorUris.MAPSME, RouteNavigatorUris.MODE_ROUTE,
            uri, "navigate:$lat,$lon", fallbackReason,
        )
        // The Google builds only open the destination point: on success tell the driver the
        // route itself is one button press away.
        if (result.success && !usesMapsmeRoute) {
            val note = appStrings.get(R.string.dispatch_mapsme_route_note)
            val combined = listOfNotNull(result.reason, note).joinToString(" ")
            return result.copy(reason = combined, navigatorNote = combined)
        }
        return result
    }

    /** Test seam — the car's own GPS point, which the Organic Maps route link carries (sll). */
    internal var currentGpsPoint: () -> Pair<Double, Double>? = {
        TrackingService.lastLocation.value?.let { it.latitude to it.longitude }
    }

    /**
     * Fires one navigation deep link and journals which app it went to (#190).
     *
     * The package is pinned for 2GIS, Waze and Maps.me: the Yandex links have always resolved
     * by scheme, and pinning them now would break any head unit whose navigator ships under
     * another package. Maps.me is pinned because Organic Maps registers the same mapsme://
     * scheme, and an unpinned link would open a chooser on the head unit.
     */
    private fun startNavigate(
        navigator: String, mode: String, uri: String, label: String, fallbackReason: String?,
    ): DispatchResult {
        Log.i(TAG, "navigate: app=$navigator mode=$mode uri=${LinkRedaction.forLog(uri)}")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (navigator == RouteNavigatorUris.DGIS || navigator == RouteNavigatorUris.WAZE) {
            intent.setPackage(RouteNavigatorUris.packageOf(navigator))
        }
        // Maps.me's scheme is shared with Organic Maps: unpinned, the head unit would show a
        // chooser between them. Pin whichever Maps.me package the chain found on the car.
        if (navigator == RouteNavigatorUris.MAPSME) {
            val pkg = RouteNavigatorUris.firstInstalledPackage(navigator, ::isPackageInstalled)
                ?: RouteNavigatorUris.MAPSME_PACKAGE
            intent.setPackage(pkg)
            if (mode == RouteNavigatorUris.MODE_ROUTE && RouteNavigatorUris.supportsMapsmeDialect(pkg)) {
                // Organic Maps with a live task: the system answers a route VIEW intent with
                // task-to-front and hands it straight to the existing MwmActivity, whose
                // onNewIntent drops the route link (live 2026-12-26). Clearing the task only
                // on MODE_ROUTE sends it through cold-start Splash without killing guidance on
                // show/search.
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
        }
        val result = tryStartActivity(intent, label)
        Log.i(TAG, "navigate: intent sent label=${LinkRedaction.forLog(label)} ok=${result.success}")
        return result.withFallbackNote(fallbackReason)
    }

    private suspend fun openUrl(action: ActionDef): DispatchResult {
        val payload = parsePayload(action.payload)
        val url = payload?.optString("url")?.takeIf(String::isNotBlank)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_url_missing))
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val result = tryStartActivity(intent, "url:$url")
        if (result.success) maybeMinimize(payload)
        return result
    }

    private suspend fun launchYandexMusic(action: ActionDef): DispatchResult {
        val payload = parsePayload(action.payload)
        val mode = payload?.optString("mode")?.takeIf(String::isNotBlank) ?: "mybeat"
        if (mode == "play") {
            val playPayload = payload ?: return DispatchResult(false, appStrings.get(R.string.dispatch_query_missing))
            val query = playPayload.optString("query").takeIf(String::isNotBlank)
                ?: return DispatchResult(false, appStrings.get(R.string.dispatch_query_missing))
            // Real playback path: playFromSearch on Yandex Music's live MediaSession actually
            // starts the top hit; the MEDIA_PLAY_FROM_SEARCH intent below only opens the search
            // screen (field defect APK 337). Needs notification-listener access (self-granted).
            val controller = runCatching { activeMediaControllers() }
                .getOrDefault(emptyList())
                .firstOrNull { it.packageName == YANDEX_MUSIC_PACKAGE }
            if (controller != null) {
                val ok = runCatching {
                    controller.transportControls.playFromSearch(query, Bundle())
                }.isSuccess
                if (ok) { maybeMinimize(playPayload); return DispatchResult(true) }
            }
            // No live session / no listener access: fall through to the search intent so the
            // command still does something visible.
            return launchYandexMusic(action.copy(
                payload = playPayload.put("mode", "search").toString()))
        }
        if (mode == "search") {
            val query = payload?.optString("query")?.takeIf(String::isNotBlank)
                ?: return DispatchResult(false, appStrings.get(R.string.dispatch_query_missing))
            val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                .setPackage(YANDEX_MUSIC_PACKAGE)
                .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                .putExtra(SearchManager.QUERY, query)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val result = tryStartActivity(intent, "yandex_music_search:$query")
            if (result.success) maybeMinimize(payload)
            return result
        }
        val deeplink = when (mode) {
            "mybeat" -> "yandexmusic://radio/user/onyourwave?play=true"
            else -> return DispatchResult(false, appStrings.get(R.string.dispatch_yandex_music_mode_unknown, mode))
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deeplink))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val result = tryStartActivity(intent, "yandex_music:$mode")
        if (result.success) maybeMinimize(payload)
        return result
    }

    // --- youtube (search / play-from-search) ---

    private suspend fun launchYoutube(action: ActionDef): DispatchResult {
        val payload = parsePayload(action.payload)
        val query = payload?.optString("query")?.takeIf(String::isNotBlank)
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_query_missing))
        val pkg = YOUTUBE_PACKAGES.firstOrNull { isPackageInstalled(it) }
            ?: return DispatchResult(false, appStrings.get(R.string.dispatch_youtube_not_installed))
        val mode = payload.optString("mode").takeIf(String::isNotBlank) ?: "play"
        val intent = when (mode) {
            // Assistant-style voice search: stock YouTube auto-plays the top hit for this intent.
            // Whether the anddea (ReVanced) build keeps that behavior is validated on-car; the
            // search screen it opens otherwise is an acceptable degradation.
            "play" -> Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                .setPackage(pkg)
                .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                .putExtra(SearchManager.QUERY, query)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            "search" -> Intent(Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query)))
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            else -> return DispatchResult(false, appStrings.get(R.string.dispatch_youtube_mode_unknown, mode))
        }
        val result = tryStartActivity(intent, "youtube_$mode:$query")
        if (result.success) maybeMinimize(payload)
        return result
    }

    private fun isPackageInstalled(pkg: String): Boolean =
        context.packageManager.getLaunchIntentForPackage(pkg) != null

    // Home key through the daemon first: Android 12 drops a background HOME intent silently, so a
    // rule fired while another app is in front would report success with nothing on screen. An
    // old or absent daemon falls back to the intent, as before.
    private suspend fun goHome(): DispatchResult {
        if (helper.pressHome()) {
            Log.i(TAG, "go_home via daemon key")
            return DispatchResult(true)
        }
        Log.i(TAG, "go_home via HOME intent (daemon key unavailable)")
        val home = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return tryStartActivity(home, "go_home")
    }

    // System Back key through the helper daemon; no speed gate, it changes no car state.
    private suspend fun goBack(): DispatchResult {
        val ok = helper.pressBack()
        Log.i(TAG, "go_back ok=$ok")
        return if (ok) DispatchResult(true)
        else DispatchResult(false, appStrings.get(R.string.dispatch_back_failed))
    }

    private suspend fun maybeMinimize(payload: JSONObject?) {
        if (payload?.optBoolean("minimize", false) != true) return
        kotlinx.coroutines.delay(MINIMIZE_DELAY_MS)
        val home = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(home)
        } catch (e: Exception) {
            Log.w(TAG, "home failed: ${e.javaClass.simpleName}")
        }
    }

    private fun tryStartActivity(intent: Intent, label: String): DispatchResult = try {
        context.startActivity(intent)
        DispatchResult(true)
    } catch (e: ActivityNotFoundException) {
        // Class name only: the message spells out the whole intent, URI with its token included.
        // The label carries the link, number or coordinates too: only what LinkRedaction leaves.
        Log.w(TAG, "${LinkRedaction.forLog(label)}: ${e.javaClass.simpleName}")
        DispatchResult(false, appStrings.get(R.string.dispatch_no_handler_app, e.javaClass.simpleName))
    } catch (e: SecurityException) {
        Log.w(TAG, "${LinkRedaction.forLog(label)} (security): ${e.javaClass.simpleName}")
        DispatchResult(false, appStrings.get(R.string.dispatch_no_permission, e.javaClass.simpleName))
    }

    // --- helpers ---

    private fun parsePayload(payload: String?): JSONObject? {
        if (payload.isNullOrBlank()) return null
        return try { JSONObject(payload) } catch (e: Exception) { null }
    }

    private fun nm(): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
}
