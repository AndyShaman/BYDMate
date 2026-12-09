package com.bydmate.app.emulator

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import com.bydmate.app.BuildConfig
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.helper.push.readSubscribeRequest
import com.bydmate.app.helper.push.writeResultTable
import com.bydmate.app.helper.push.writeStatusTable
import com.bydmate.app.helper.readBatchIntoReply
import kotlinx.coroutines.CoroutineScope

/**
 * The emulator's stand-in for the helper daemon binder: the same interface descriptor and the
 * same subset of [HelperBinderProtocol] transactions the car path needs, answered from the
 * [EmulatorCarModel] instead of the vendor autoservice service. Protocol routing only — the
 * vehicle state lives in the model, the push channel in [EmulatorPushPump].
 *
 * What is answered, and why exactly this subset:
 *  - the vehicle plane: TX_READ / TX_READ_BATCH / TX_WRITE (the poll loop, the snapshots, the
 *    command channels) and the fid push verbs, so the fast lanes see real changes too;
 *  - the handshake: TX_PING (isAlive), TX_GET_VERSION (HelperBootstrap's staleness check —
 *    answering our own VERSION_CODE makes bootstrap converge with no ADB at all),
 *    TX_REGISTER_CLIENT, TX_DUMP_FIDS (an empty catalog keeps the compiled fid addresses);
 *  - the car-system conveniences that have no tablet meaning (settings put global, the
 *    accessibility / READ_LOGS / notification-listener grants, the key presses): accepted as
 *    no-ops so the features behind them degrade as "done, nothing to do" instead of erroring;
 *  - everything else falls through to `super` — the client reads a plain `false` transact and
 *    maps it to "the daemon does not know this code", the same verdict a real daemon gives on an
 *    older firmware (split screen, cluster projection, HUD, DTC jobs and the recorder all take
 *    their unsupported paths that way).
 */
class EmulatorBinder(
    private val model: EmulatorCarModel,
    scope: CoroutineScope,
) : Binder() {

    private val pump = EmulatorPushPump(model, scope)

    init {
        attachInterface(null, HelperBinderProtocol.DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // The descriptor request carries no interface token — answer it before enforceInterface,
        // same as the daemon does (HelperDaemon.onTransact, storm-1986).
        if (code == IBinder.INTERFACE_TRANSACTION) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(HelperBinderProtocol.DESCRIPTOR)
        return handle(code, data, reply) ?: super.onTransact(code, data, reply, flags)
    }

    /** The answered transactions; null = not handled, the caller falls through to `super`. */
    private fun handle(code: Int, data: Parcel, reply: Parcel?): Boolean? = when (code) {
        HelperBinderProtocol.TX_READ,
        HelperBinderProtocol.TX_READ_BATCH,
        HelperBinderProtocol.TX_WRITE,
        -> handleVehiclePlane(code, data, reply)

        HelperBinderProtocol.TX_PUSH_SUBSCRIBE,
        HelperBinderProtocol.TX_PUSH_UNSUBSCRIBE,
        HelperBinderProtocol.TX_PUSH_STATUS,
        -> handlePushPlane(code, data, reply)

        HelperBinderProtocol.TX_PING,
        HelperBinderProtocol.TX_GET_VERSION,
        HelperBinderProtocol.TX_REGISTER_CLIENT,
        HelperBinderProtocol.TX_DUMP_FIDS,
        HelperBinderProtocol.TX_PUT_GLOBAL_SETTING,
        HelperBinderProtocol.TX_ENABLE_ACCESSIBILITY,
        HelperBinderProtocol.TX_RECOVER_ACCESSIBILITY,
        HelperBinderProtocol.TX_GRANT_READ_LOGS,
        HelperBinderProtocol.TX_ENABLE_NOTIFICATION_LISTENER,
        HelperBinderProtocol.TX_DISALLOW_NOTIFICATION_LISTENER,
        HelperBinderProtocol.TX_PRESS_BACK,
        HelperBinderProtocol.TX_PRESS_HOME,
        -> handleHandshakeAndNoops(code, data, reply)

        else -> null
    }

    /** The data plane: what the poll loop, the snapshots and the command channels exchange. */
    private fun handleVehiclePlane(code: Int, data: Parcel, reply: Parcel?): Boolean {
        when (code) {
            HelperBinderProtocol.TX_READ -> {
                data.readInt() // tx — the wire carries it; the model encodes per its own table
                val dev = data.readInt()
                val fid = data.readInt()
                val word = model.rawWord(dev, fid)
                if (word == null) {
                    reply?.writeInt(STATUS_ERROR)
                    reply?.writeInt(0)
                } else {
                    reply?.writeInt(STATUS_OK)
                    reply?.writeInt(word)
                }
            }

            HelperBinderProtocol.TX_READ_BATCH -> {
                // Same server body as the daemon's: count + triples in, count + (status, word)
                // out (AutoserviceTransact.readBatchIntoReply — shared on purpose, one format).
                readBatchIntoReply(data, reply) { _, dev, fid ->
                    model.rawWord(dev, fid)?.let { STATUS_OK to it } ?: (STATUS_ERROR to 0)
                }
            }

            else -> {
                // TX_WRITE. 1 = real action, 0 = accepted no-op, <0 = error (unknown address,
                // or the car refuses — the bridge's refuse mode) — the semantics writeStatus
                // logs.
                val dev = data.readInt()
                val fid = data.readInt()
                val value = data.readInt()
                reply?.writeInt(
                    when (model.applyWrite(dev, fid, value)) {
                        EmulatorCarModel.CommandResult.ACTED -> STATUS_ACTED
                        EmulatorCarModel.CommandResult.NOOP -> STATUS_OK
                        else -> STATUS_ERROR
                    },
                )
                reply?.writeInt(0)
            }
        }
        return true
    }

    /** The push channel verbs, delegated to the pump. */
    private fun handlePushPlane(code: Int, data: Parcel, reply: Parcel?): Boolean {
        when (code) {
            HelperBinderProtocol.TX_PUSH_SUBSCRIBE -> {
                val cb = data.readStrongBinder()
                val requested = readSubscribeRequest(data)
                val results = pump.subscribe(cb, requested)
                reply?.writeInt(0)
                reply?.let { writeResultTable(it, results) }
            }

            HelperBinderProtocol.TX_PUSH_UNSUBSCRIBE -> {
                reply?.writeInt(0)
                reply?.writeInt(pump.unsubscribe())
            }

            else -> {
                reply?.writeInt(0)
                reply?.let { writeStatusTable(it, pump.status()) }
            }
        }
        return true
    }

    /**
     * The handshake and the no-op conveniences. TX_GET_VERSION answers our own VERSION_CODE:
     * bootstrap's live staleness query then always matches, and no spawn/kill path ever runs on
     * the tablet. TX_DUMP_FIDS returns an empty catalog, which keeps the compiled fid addresses
     * — the table the model's state was built against. The rest are car-system conveniences with
     * no tablet meaning: accepted without doing anything (see the class doc).
     */
    private fun handleHandshakeAndNoops(code: Int, data: Parcel, reply: Parcel?): Boolean {
        when (code) {
            HelperBinderProtocol.TX_GET_VERSION -> {
                reply?.writeInt(STATUS_OK)
                reply?.writeInt(BuildConfig.VERSION_CODE)
            }

            HelperBinderProtocol.TX_DUMP_FIDS -> {
                data.readInt()
                reply?.writeInt(STATUS_OK)
                reply?.writeInt(0)
                reply?.writeByteArray(ByteArray(0))
            }

            HelperBinderProtocol.TX_PUT_GLOBAL_SETTING -> {
                data.readString()
                data.readInt()
                reply?.writeInt(STATUS_OK)
                reply?.writeInt(0)
            }

            HelperBinderProtocol.TX_DISALLOW_NOTIFICATION_LISTENER -> reply?.writeInt(STATUS_OK)

            else -> {
                if (code == HelperBinderProtocol.TX_REGISTER_CLIENT) data.readStrongBinder()
                reply?.writeInt(STATUS_OK)
                reply?.writeInt(0)
            }
        }
        return true
    }

    companion object {
        // Autoservice status words the clients accept on (HelperClient companion):
        // reads only on 0, writes on >= 0, and 1 distinguishes a real action from a no-op.
        const val STATUS_OK = 0
        const val STATUS_ACTED = 1
        const val STATUS_ERROR = -1
    }
}
