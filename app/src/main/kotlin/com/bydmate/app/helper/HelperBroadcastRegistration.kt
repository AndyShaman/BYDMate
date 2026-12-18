package com.bydmate.app.helper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.bydmate.app.BuildConfig
import kotlin.system.exitProcess

// How often the broadcast transport re-announces the binder while no app process holds it.
private const val REANNOUNCE_INTERVAL_MS = 10_000L

/**
 * Registers the daemon Binder with ServiceManager, or publishes it via explicit broadcast
 * when the firmware refuses `addService` to the shell domain (#64 / #148).
 */
internal fun registerDaemonBinder(
    smCls: Class<*>,
    helperBinder: IBinder,
    systemContext: Context?,
    spawnToken: String?,
    daemonUserId: Int,
): String {
    val addError = runCatching {
        smCls.getMethod("addService", String::class.java, IBinder::class.java)
            .invoke(null, HelperBinderProtocol.SERVICE_NAME, helperBinder)
    }.exceptionOrNull() ?: return "servicemanager"
    if (addError !is Exception) throw addError

    System.err.println("ERR: addService ${describeBootstrapFailure(addError)}")
    return when (decideRegistrationFallback(systemContext != null, spawnToken != null)) {
        RegistrationFallback.EXIT_NO_CONTEXT -> {
            System.err.println("ERR: broadcast fallback unavailable: no system context")
            // exitProcess so the OS releases the file lock we hold; a bare return would
            // leave a hung lock-holding daemon and block every future spawn.
            exitProcess(4)
        }
        RegistrationFallback.EXIT_NO_TOKEN -> {
            System.err.println("ERR: broadcast fallback unavailable: no spawn token")
            exitProcess(4)
        }
        RegistrationFallback.BROADCAST -> {
            runCatching {
                BroadcastRegistration.publishAndSchedule(
                    systemContext!!,
                    helperBinder,
                    spawnToken!!,
                    daemonUserId,
                )
            }.onFailure { be ->
                if (be !is Exception) throw be
                System.err.println("ERR: broadcast ${describeBootstrapFailure(be)}")
                exitProcess(5)
            }
            HelperBinderHolder.TRANSPORT_BROADCAST
        }
    }
}

/**
 * Spawn token passed as args[1]. Absent (or blank) when an app version older than the
 * broadcast fallback did the spawn — then only the addService path can deliver the Binder.
 */
internal fun spawnTokenFrom(args: Array<String>): String? =
    args.getOrNull(1)?.takeIf { it.isNotBlank() }

/** What to do after ServiceManager.addService refused us — see [decideRegistrationFallback]. */
internal enum class RegistrationFallback {
    /** No system Context: nothing can send a broadcast from this process. */
    EXIT_NO_CONTEXT,
    /** No spawn token: the app could not authenticate the intent, so we must not send one. */
    EXIT_NO_TOKEN,
    /** Hand the Binder to the app in a broadcast. */
    BROADCAST,
}

/**
 * The whole decision after a refused addService, split out from the Android-dependent sender
 * so it can be unit-tested. Both preconditions are hard: without a Context there is no
 * sendBroadcast, and without a token the app has no way to tell our intent from a forged one
 * (the receiver is exported — the sender is the shell uid, not our own process).
 */
internal fun decideRegistrationFallback(hasSystemContext: Boolean, hasToken: Boolean): RegistrationFallback =
    when {
        !hasSystemContext -> RegistrationFallback.EXIT_NO_CONTEXT
        !hasToken -> RegistrationFallback.EXIT_NO_TOKEN
        else -> RegistrationFallback.BROADCAST
    }

/**
 * Whether the binder still has to be announced. Only the broadcast transport needs it at all —
 * on firmwares where addService worked the app re-looks the daemon up by name after any restart.
 */
internal fun shouldReannounce(transport: String, clientRegistered: Boolean): Boolean =
    transport == HelperBinderHolder.TRANSPORT_BROADCAST && !clientRegistered

/**
 * Intent flags of the binder broadcast. Only the first delivery may wake a stopped package: every
 * re-announce that did so would restart an app the user just force-stopped.
 */
internal fun binderIntentFlags(includeStopped: Boolean): Int =
    if (includeStopped) Intent.FLAG_INCLUDE_STOPPED_PACKAGES else 0

internal object BroadcastRegistration {
    /** App-side binder registered over TX_REGISTER_CLIENT; null while no app process holds ours. */
    @Volatile private var helperClientBinder: IBinder? = null

    /** Re-announce broadcasts sent since the last client registration — diagnostic counter only. */
    @Volatile private var reannounceCount = 0

    /** Re-arms the re-announce timer once the registered client dies; null on the addService path. */
    @Volatile private var resumeReannounce: (() -> Unit)? = null

    fun handleLifecycleTransact(code: Int, data: Parcel, reply: Parcel?): Boolean = when (code) {
        HelperBinderProtocol.TX_PING -> runCatching {
            reply?.writeInt(0)
            true
        }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

        HelperBinderProtocol.TX_GET_VERSION -> runCatching {
            // VERSION_CODE is frozen at spawn time: the daemon's CLASSPATH is fixed to the
            // APK that spawned it, so this reflects the exact app version the daemon carries.
            reply?.writeInt(0)
            reply?.writeInt(BuildConfig.VERSION_CODE)
            true
        }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

        HelperBinderProtocol.TX_REGISTER_CLIENT -> runCatching {
            registerHelperClient(data.readStrongBinder())
            reply?.writeInt(0)
            true
        }.getOrElse { reply?.writeInt(-1); true }

        else -> false
    }

    fun publishAndSchedule(ctx: Context, binder: IBinder, token: String, userId: Int) {
        publishBinderByBroadcast(ctx, binder, token, includeStopped = true, userId = userId)
        // One delivery is not enough: the app process is recreated (service restart, task
        // removed, memory pressure) far more often than the daemon, and a recreated process
        // has no binder. Keep announcing until a client registers (#64/#148).
        scheduleReannounce(ctx, binder, token, userId = userId)
    }

    /**
     * Hands [binder] to the app in an explicit broadcast — the D+ (aps_diplus) recipe for firmwares
     * where the shell domain may transact with autoservice but may not register a service name.
     *
     * Explicit component + package so no other app can receive it, and on the FIRST delivery
     * FLAG_INCLUDE_STOPPED_PACKAGES so a force-stopped app (the state right after an update) is still
     * woken. The token lets the app authenticate the sender; version and pid are diagnostics for the dump.
     */
    @android.annotation.SuppressLint("MissingPermission") // Daemon runs under shell uid (INTERACT_ACROSS_USERS_FULL).
    private fun publishBinderByBroadcast(
        ctx: Context,
        binder: IBinder,
        token: String,
        includeStopped: Boolean = true,
        userId: Int = 0,
    ) {
        val extras = Bundle().apply {
            putBinder(HelperBinderProtocol.KEY_BINDER, binder)
            putString(HelperBinderProtocol.KEY_TOKEN, token)
            putLong(HelperBinderProtocol.KEY_VERSION, BuildConfig.VERSION_CODE.toLong())
            putInt(HelperBinderProtocol.KEY_PID, android.os.Process.myPid())
        }
        val intent = Intent(HelperBinderProtocol.ACTION_BINDER)
            .setComponent(ComponentName(HelperBinderProtocol.APP_PACKAGE, HelperBinderProtocol.RECEIVER_CLASS))
            .setPackage(HelperBinderProtocol.APP_PACKAGE)
            .addFlags(binderIntentFlags(includeStopped))
            .putExtra(HelperBinderProtocol.EXTRA_BUNDLE, extras)
        if (userId > 0) {
            // Secondary Android user (e.g. AAOS user 10 on Android 14, #472): systemContext belongs
            // to user 0, so a plain sendBroadcast never reaches our receiver in the driver's user.
            val userHandle = android.os.UserHandle::class.java
                .getMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, userId) as android.os.UserHandle
            println("BROADCAST user=$userId")
            System.out.flush()
            ctx.sendBroadcastAsUser(intent, userHandle)
        } else {
            ctx.sendBroadcast(intent)
        }
    }

    /**
     * Repeats [publishBinderByBroadcast] every [REANNOUNCE_INTERVAL_MS] while no app process has
     * registered. Uncapped on purpose: one explicit intent per 10 s costs nothing, and it is
     * self-limiting — a running app registers within seconds of receiving the binder.
     */
    private fun scheduleReannounce(ctx: Context, binder: IBinder, token: String, userId: Int = 0) {
        val handler = android.os.Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (!shouldReannounce(HelperBinderHolder.TRANSPORT_BROADCAST, helperClientBinder != null)) return
                // includeStopped = false: the user force-stopping the app kills our client binder and
                // resumes this timer — waking the app back up would override that stop. A process
                // restarted normally still receives it.
                runCatching { publishBinderByBroadcast(ctx, binder, token, includeStopped = false, userId = userId) }
                reannounceCount++
                println("REANNOUNCE n=$reannounceCount")
                System.out.flush()
                handler.postDelayed(this, REANNOUNCE_INTERVAL_MS)
            }
        }
        resumeReannounce = {
            // removeCallbacks first: a register+die in the same interval could otherwise leave two
            // chains posting in parallel.
            handler.removeCallbacks(tick)
            handler.postDelayed(tick, REANNOUNCE_INTERVAL_MS)
        }
        handler.postDelayed(tick, REANNOUNCE_INTERVAL_MS)
    }

    /** TX_REGISTER_CLIENT body: remember the app's binder and stop announcing until it dies. */
    private fun registerHelperClient(client: IBinder?) {
        if (client == null) return
        helperClientBinder = client
        reannounceCount = 0
        println("CLIENT registered")
        System.out.flush()
        runCatching {
            client.linkToDeath({
                helperClientBinder = null
                println("CLIENT died")
                System.out.flush()
                resumeReannounce?.invoke()
            }, 0)
        }.onFailure {
            // Already dead between the transact and the link — that is no client at all.
            helperClientBinder = null
            resumeReannounce?.invoke()
        }
    }
}
