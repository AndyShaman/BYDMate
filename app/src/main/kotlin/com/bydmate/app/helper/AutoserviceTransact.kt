package com.bydmate.app.helper

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.bydmate.app.helper.cells.CellListenResult
import com.bydmate.app.helper.cells.CellStreamTap
import com.bydmate.app.helper.cells.writeCellListenReply
import com.bydmate.app.helper.cells.writeCellStreamSnapshot
import com.bydmate.app.helper.push.FidPushRegistry
import com.bydmate.app.helper.push.readSubscribeRequest
import com.bydmate.app.helper.push.writeResultTable
import com.bydmate.app.helper.push.writeStatusTable

/**
 * Vehicle autoservice read/write/batch, fid push subscription, and read-only cell-stream
 * Binder verbs for [HelperDaemon].
 */
internal fun handleVehicleTransact(
    code: Int,
    data: Parcel,
    reply: Parcel?,
    svc: IBinder,
    autoIface: String,
): Boolean = when (code) {
    HelperBinderProtocol.TX_READ -> VehicleHandlers.read(data, reply, svc, autoIface)
    HelperBinderProtocol.TX_READ_BATCH -> VehicleHandlers.readBatch(data, reply, svc, autoIface)
    HelperBinderProtocol.TX_WRITE -> VehicleHandlers.write(data, reply, svc, autoIface)
    HelperBinderProtocol.TX_PUSH_SUBSCRIBE -> VehicleHandlers.pushSubscribe(data, reply)
    HelperBinderProtocol.TX_PUSH_UNSUBSCRIBE -> VehicleHandlers.pushUnsubscribe(reply)
    HelperBinderProtocol.TX_PUSH_STATUS -> VehicleHandlers.pushStatus(reply)
    HelperBinderProtocol.TX_CELL_STREAM_LISTEN,
    HelperBinderProtocol.TX_CELL_STREAM_SNAPSHOT -> VehicleHandlers.cellStream(code, data, reply)
    else -> false
}

private object VehicleHandlers {
    fun read(data: Parcel, reply: Parcel?, svc: IBinder, autoIface: String): Boolean = runCatching {
        val tx = data.readInt()
        val dev = data.readInt()
        val fid = data.readInt()
        val (status, retInt) = autoserviceTransact(svc, autoIface, tx, dev, fid, 0, writeValue = false)
        reply?.writeInt(status)
        reply?.writeInt(retInt)
        true
    }.getOrElse {
        reply?.writeInt(-1)
        reply?.writeInt(0)
        true
    }

    fun readBatch(data: Parcel, reply: Parcel?, svc: IBinder, autoIface: String): Boolean = runCatching {
        readBatchIntoReply(data, reply) { tx, dev, fid ->
            autoserviceTransact(svc, autoIface, tx, dev, fid, 0, writeValue = false)
        }
        true
    }.getOrElse {
        reply?.writeInt(0)
        true
    }

    fun write(data: Parcel, reply: Parcel?, svc: IBinder, autoIface: String): Boolean = runCatching {
        val dev = data.readInt()
        val fid = data.readInt()
        val value = data.readInt()
        val (status, retInt) = autoserviceTransact(svc, autoIface, 6, dev, fid, value, writeValue = true)
        reply?.writeInt(status)
        reply?.writeInt(retInt)
        true
    }.getOrElse {
        reply?.writeInt(-1)
        reply?.writeInt(0)
        true
    }

    fun pushSubscribe(data: Parcel, reply: Parcel?): Boolean = runCatching {
        val callback = data.readStrongBinder()
        val subs = readSubscribeRequest(data)
        val results = FidPushRegistry.subscribe(subs, callback, Binder.getCallingUid())
        reply?.writeInt(0)
        reply?.let { writeResultTable(it, results) }
        true
    }.getOrElse { e ->
        android.util.Log.w("FidPush", "TX_PUSH_SUBSCRIBE failed", e)
        reply?.writeInt(-1)
        reply?.writeInt(0)
        true
    }

    fun pushUnsubscribe(reply: Parcel?): Boolean = runCatching {
        reply?.writeInt(0)
        reply?.writeInt(FidPushRegistry.unsubscribe())
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun pushStatus(reply: Parcel?): Boolean = runCatching {
        reply?.writeInt(0)
        reply?.let { writeStatusTable(it, FidPushRegistry.status()) }
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    /**
     * Handles [HelperBinderProtocol.TX_CELL_STREAM_LISTEN] and [HelperBinderProtocol.TX_CELL_STREAM_SNAPSHOT]:
     * the read-only per-cell stream (registerListener / unregisterListener only).
     */
    fun cellStream(code: Int, data: Parcel, reply: Parcel?): Boolean = runCatching {
        if (code == HelperBinderProtocol.TX_CELL_STREAM_LISTEN) {
            val result = CellStreamTap.listen(data.readInt() == 1)
            reply?.let { writeCellListenReply(it, result) }
        } else {
            val snapshot = CellStreamTap.snapshot(data.readInt(), data.readInt())
            reply?.writeInt(0)
            reply?.let { writeCellStreamSnapshot(it, snapshot) }
        }
        true
    }.getOrElse { e ->
        android.util.Log.w("CellStream", "transact $code failed", e)
        if (code == HelperBinderProtocol.TX_CELL_STREAM_LISTEN) {
            reply?.let {
                writeCellListenReply(it, CellListenResult(CellListenResult.STATUS_FAILED, describeRootCause(e)))
            }
        } else {
            reply?.writeInt(-1)
        }
        true
    }
}

/**
 * Performs a single autoservice Binder transact and returns (status, retInt).
 *
 * [tx] is the transact code (5=getInt, 6=setInt, 7=getDouble raw int, 9=getBuffer).
 * [writeValue] controls whether [value] is written into the parcel (true for setInt/tx=6 only).
 *
 * Semantics match the proven logic from the TCP daemon:
 *   avail >= 4 → status = reply.readInt() else -999
 *   avail >= 8 → retInt = reply.readInt() else 0
 */
internal fun autoserviceTransact(
    svc: IBinder,
    autoIface: String,
    tx: Int,
    dev: Int,
    fid: Int,
    value: Int,
    writeValue: Boolean
): Pair<Int, Int> = autoserviceTransactOrNull(svc, autoIface, tx, dev, fid, value, writeValue)
    .let { (status, retInt) -> status to (retInt ?: 0) }

/**
 * [autoserviceTransact] without the 0 stand-in: retInt is null when the reply carries no value
 * word. For the diagnostic jobs' speed gate, where a missing value must read as unknown, not 0.
 */
internal fun autoserviceTransactOrNull(
    svc: IBinder,
    autoIface: String,
    tx: Int,
    dev: Int,
    fid: Int,
    value: Int,
    writeValue: Boolean
): Pair<Int, Int?> {
    val data2 = Parcel.obtain()
    val reply2 = Parcel.obtain()
    return try {
        data2.writeInterfaceToken(autoIface)
        data2.writeInt(dev)
        data2.writeInt(fid)
        if (writeValue) data2.writeInt(value)
        svc.transact(tx, data2, reply2, 0)
        val avail = reply2.dataAvail()
        val status = if (avail >= 4) reply2.readInt() else -999
        val retInt = if (avail >= 8) reply2.readInt() else null
        status to retInt
    } finally {
        data2.recycle()
        reply2.recycle()
    }
}

/**
 * Buffer sibling of [autoserviceTransact]: autoservice setBuffer (tx 14), whose parcel carries a
 * byte array instead of an int. [bytes] goes out exactly as given; the instrument's road-name
 * field wants UTF-16LE without a BOM, and that encoding is the caller's business.
 *
 * Same (status, retInt) semantics as [autoserviceTransact].
 */
internal fun autoserviceTransactBuffer(
    svc: IBinder,
    autoIface: String,
    dev: Int,
    fid: Int,
    bytes: ByteArray
): Pair<Int, Int> {
    val data2 = Parcel.obtain()
    val reply2 = Parcel.obtain()
    return try {
        data2.writeInterfaceToken(autoIface)
        data2.writeInt(dev)
        data2.writeInt(fid)
        data2.writeByteArray(bytes)
        svc.transact(14, data2, reply2, 0)
        val avail = reply2.dataAvail()
        val status = if (avail >= 4) reply2.readInt() else -999
        val retInt = if (avail >= 8) reply2.readInt() else 0
        status to retInt
    } finally {
        data2.recycle()
        reply2.recycle()
    }
}

/**
 * TX_READ_BATCH body. Reads `count` then count × (tx, dev, fid) triples from [data],
 * invokes [doTransact] per triple, writes `count` then count × (status, value) pairs
 * to [reply]. A throwing [doTransact] yields (-998, 0) for that item and the batch
 * continues — one bad fid must not poison the other 57. Invalid count → single 0.
 */
internal fun readBatchIntoReply(
    data: Parcel,
    reply: Parcel?,
    doTransact: (tx: Int, dev: Int, fid: Int) -> Pair<Int, Int>
) {
    val n = data.readInt()
    if (n < 1 || n > HelperBinderProtocol.MAX_BATCH_ITEMS) {
        reply?.writeInt(0)
        return
    }
    val triples = IntArray(n * 3)
    for (i in 0 until n * 3) triples[i] = data.readInt()
    reply?.writeInt(n)
    for (i in 0 until n) {
        val (status, retInt) = runCatching {
            doTransact(triples[i * 3], triples[i * 3 + 1], triples[i * 3 + 2])
        }.getOrElse { -998 to 0 }
        reply?.writeInt(status)
        reply?.writeInt(retInt)
    }
}
