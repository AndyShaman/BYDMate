package com.bydmate.app.data.push

import android.os.Binder
import android.os.Parcel
import android.util.Log
import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.data.nativestack.FidCatalog
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.helper.push.FID_PUSH_OK
import com.bydmate.app.helper.push.FidPushEvent
import com.bydmate.app.helper.push.FidPushResult
import com.bydmate.app.helper.push.FidPushStatus
import com.bydmate.app.helper.push.FidPushSub
import com.bydmate.app.helper.push.readPushEvents
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App end of the fid push channel: hands the daemon a callback binder, receives the events the
 * vendor listeners produce, lays them into the live snapshot and republishes them as a flow for
 * consumers that must react faster than the poll (the blind-spot loop). A few ADAS states ride
 * along for the trace alone ([PushStateTrace]); they are not FidMap fields and reach no consumer.
 *
 * The poll is untouched and stays the source of truth — a push only moves a value forward between
 * two ticks, and a snapshot that does not exist yet is never invented.
 */
@Singleton
class FidPushChannel @Inject constructor(
    private val helper: HelperClient,
) {

    private val _events = MutableSharedFlow<FidPushEvent>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<FidPushEvent> = _events.asSharedFlow()

    /** Whole 200 ms daemon flushes so snapshot patching folds a burst in one DiParsData copy. */
    private val _batches = MutableSharedFlow<List<FidPushEvent>>(
        extraBufferCapacity = BATCH_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val batches: SharedFlow<List<FidPushEvent>> = _batches.asSharedFlow()

    /**
     * The binder the daemon pushes into. Never registered anywhere: the daemon only ever gets it
     * through TX_PUSH_SUBSCRIBE, and the interface token keeps anything else out.
     */
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != HelperBinderProtocol.TX_PUSH_EVENT) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(HelperBinderProtocol.PUSH_CALLBACK_DESCRIPTOR)
            val now = System.currentTimeMillis()
            val events = readPushEvents(data, now)
            com.bydmate.app.diagnostics.PerfMetrics.recordPushBurst(events.size)
            if (events.isNotEmpty()) {
                for (event in events) {
                    states.onEvent(event.fid, fieldByFid[event.fid], event.intValue)
                    _events.tryEmit(event)
                }
                _batches.tryEmit(events)
            }
            return true
        }
    }

    private val states = PushStateTrace()

    /** Last outcome table the daemon reported; empty = no subscription in force. */
    @Volatile var results: List<FidPushResult> = emptyList()
        private set

    /** How often the subscription was (re)installed — a rising number means a restarting daemon. */
    @Volatile var resubscribes: Int = 0
        private set

    /** elapsedRealtime of the last installed subscription; 0 = none in force. */
    @Volatile private var subscribedAtElapsed: Long = 0L

    /** fid → FidMap field, for the address table the current subscription was built from. */
    @Volatile private var fieldByFid: Map<Int, String> = emptyMap()

    /** FidMap field the fid belongs to in the subscription in force, or null when it is not ours or moved. */
    fun fieldFor(fid: Int): String? =
        fieldByFid[fid]?.takeIf { FidAddresses.fid(it) == fid }

    /** Snapshot of the wave and ADAS subscriptions installed by one [subscribeOnce] pass. */
    private data class InstalledSubscription(
        val subs: List<FidPushSub>,
        val adas: List<PushStateTrace.AdasState>,
    )

    /**
     * (Re)installs the subscription with the fid addresses in force right now. Called whenever the
     * daemon became available or the firmware catalog moved the addresses — both are rare, and the
     * daemon side treats a repeat as a clean reinstall, so there is no state to keep in step here.
     * [catalog] gives this car's fid catalog, null while none has been read; it decides which ADAS
     * states ride along.
     *
     * Calls may overlap. One that started before [FidAddresses] or the catalog updated and finished
     * after a newer install has just installed stale addresses or ADAS states, so after an install
     * both [waveSubs] and [confirmedAdas] are checked again, and any difference gets one more pass.
     * When neither moved during the call, one daemon call runs, as always.
     */
    suspend fun resubscribe(reason: String, catalog: () -> FidCatalog?) {
        var passes = 0
        do {
            val installed = subscribeOnce(reason, catalog) ?: break
            passes++
        } while (passes < MAX_PASSES && subscriptionDrifted(installed, catalog()))
    }

    private fun subscriptionDrifted(installed: InstalledSubscription, catalog: FidCatalog?): Boolean {
        val nextSubs = waveSubs()
        return nextSubs != installed.subs || confirmedAdas(catalog, nextSubs) != installed.adas
    }

    /**
     * One install; returns the wave and ADAS subscriptions it installed, or null when the daemon
     * returned no table.
     */
    private suspend fun subscribeOnce(reason: String, catalog: () -> FidCatalog?): InstalledSubscription? {
        val fields = FidPushApplier.PUSH_FIELDS
        val subs = waveSubs()
        val current = catalog()
        val adas = confirmedAdas(current, subs)
        // Set before the subscription goes out, so a state this catalog does not confirm is never
        // traced by name, even from a packet of the subscription it replaces.
        states.adas = adas.associate { it.fid to it.name }
        val table = helper.pushSubscribe(callback, subs + adas.map { FidPushSub(it.fid, PushStateTrace.ADAS_DEVICE) })
        traceAdas(current, adas.size, installed = table != null)
        if (table == null) {
            results = emptyList()
            fieldByFid = emptyMap()
            Log.w(TAG, "resubscribe ($reason): daemon unreachable")
            return null
        }
        results = table
        fieldByFid = fields.indices.associate { subs[it].fid to fields[it] }
        subscribedAtElapsed = android.os.SystemClock.elapsedRealtime()
        resubscribes++
        val ok = table.count { it.outcome == FID_PUSH_OK }
        Log.i(TAG, "resubscribe ($reason): ok=$ok failed=${table.size - ok}")
        return InstalledSubscription(subs, adas)
    }

    /** The FidMap wave at the addresses in force right now. */
    private fun waveSubs(): List<FidPushSub> =
        FidPushApplier.PUSH_FIELDS.map { FidPushSub(FidAddresses.fid(it), FidAddresses.device(it)) }

    /** One line per call: what was decided about the ADAS states, and whether the daemon took it. */
    private fun traceAdas(catalog: FidCatalog?, confirmed: Int, installed: Boolean) {
        // No table can mean an unreachable daemon, a refusal, an unreadable reply or a busy transport.
        val result = if (installed) null else "unconfirmed"
        if (catalog == null) {
            Trace.event(TraceArea.CAR, "adas-subscribe", "reason" to "no-catalog", "result" to result)
        } else {
            Trace.event(
                TraceArea.CAR, "adas-subscribe",
                "confirmed" to confirmed, "skipped" to PushStateTrace.ADAS_STATES.size - confirmed, "result" to result,
            )
        }
    }

    /**
     * The ADAS states to ride after the wave: only where this car's catalog gives the symbol the
     * same fid (another platform may number it differently, or use that number for something
     * else), none without a catalog, and never a fid a field already holds here — the daemon keys
     * its tables by fid, so a shared one would take that field's row over.
     */
    private fun confirmedAdas(catalog: FidCatalog?, subs: List<FidPushSub>): List<PushStateTrace.AdasState> {
        if (catalog == null) return emptyList()
        return PushStateTrace.ADAS_STATES.filter { state ->
            catalog.fidOf(state.symbol) == state.fid && subs.none { it.fid == state.fid }
        }
    }

    /** The `--- fid push ---` section of the diagnostic dump. */
    suspend fun diagnosticsSnapshot(): List<String> {
        val local = results
        if (local.isEmpty()) return listOf("no subscription")
        val status: FidPushStatus? = helper.pushStatus()
        val rows = status?.rows.orEmpty().associateBy { it.fid }
        // The daemon re-reports outcomes: a `sent` row confirmed by its first event reads OK there.
        val outcomes = local.associate { it.fid to (rows[it.fid]?.outcome ?: it.outcome) }
        val ok = outcomes.values.count { it == FID_PUSH_OK }
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val lines = mutableListOf(
            "subscribed=${local.size} ok=$ok failed=${local.size - ok}"
        )
        for (result in local) {
            val field = labelOf(result.fid)
            val row = rows[result.fid]
            val age = row?.lastTsElapsed?.takeIf { it > 0 }?.let { (nowElapsed - it) / 1000 }
            lines += "$field ${result.fid} dev=${result.device} ${outcomes[result.fid]} " +
                "events=${row?.events ?: 0} last=${row?.lastIntValue ?: "-"} age=${age ?: "-"}s"
        }
        lines += if (status == null) {
            "callback: status unavailable (daemon unreachable)"
        } else {
            "callback: ${if (status.callbackAlive) "alive" else "dead"} deliver errors=${status.deliverErrors}"
        }
        if (status != null) {
            lines += "delivery: packets=${status.packets} events=${status.events} coalesced=${status.coalesced}"
        }
        lines += "resubscribes=$resubscribes"
        // Subscribed, accepted, silent — while the poll keeps reading the field. The one
        // shape a "push is live" verdict cannot be read off the table above.
        lines += FidPushDiagnostics.pollVsPushLines(
            rows = pollPushRows(local, outcomes, rows),
            sinceSubscribeMs = if (subscribedAtElapsed == 0L) 0L else nowElapsed - subscribedAtElapsed,
        )
        return lines
    }

    /** Dump name of a subscribed fid: its FidMap field, or the trace name of a confirmed ADAS state. */
    private fun labelOf(fid: Int): String = fieldByFid[fid] ?: states.adas[fid] ?: "?"

    private fun pollPushRows(
        local: List<FidPushResult>,
        outcomes: Map<Int, String>,
        rows: Map<Int, com.bydmate.app.helper.push.FidPushStatusRow>,
    ): List<FidPushDiagnostics.PollPushRow> {
        val polled = com.bydmate.app.data.nativestack.PollFieldValues.latest()
        return local.map { result ->
            val field = labelOf(result.fid)
            FidPushDiagnostics.PollPushRow(
                field = field,
                fid = result.fid,
                subscribed = outcomes[result.fid] == FID_PUSH_OK,
                events = rows[result.fid]?.events ?: 0,
                pollValue = polled[field],
            )
        }
    }

    private companion object {
        const val TAG = "FidPush"
        const val BATCH_BUFFER = 256

        /** Installs per [resubscribe] call: the first, and one more when the catalog moved during it. */
        const val MAX_PASSES = 2

        /** Room for a few whole flushes (one event per subscribed fid each) before the collector runs. */
        const val EVENT_BUFFER = 256
    }
}
