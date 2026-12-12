package com.bydmate.app.emulator

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import org.json.JSONArray
import org.json.JSONObject

/**
 * The stage-2 bridge: one port on the tablet serving BOTH the control page (static HTML from
 * assets) and the WebSocket the panel talks over. Any browser on the same Wi-Fi opens
 * http://&lt;tablet-ip&gt;:[port] and gets the remote for the virtual car — no install, no
 * hosting.
 *
 * The protocol is JSON over the socket, field names are FidMap names (one dictionary for the
 * whole emulator):
 *  - on connect the bridge sends `{"type":"hello","catalog":[fields],"snapshot":{field:value}}`
 *    — the catalog is self-describing (name/device/fid/decoder per field straight from
 *    [EmulatorCarModel.fieldCatalog]), so the panel renders every field without hardcoding any;
 *  - every 500 ms it diffs the store and sends `{"type":"delta","v":{...}}` for changed fields;
 *  - every command the BYDMate app writes lands as `{"type":"command",...}` (the journal tab);
 *  - the panel sends `{"type":"set","v":{field:value}}` — [EmulatorCarModel.setSemantic], full
 *    access: the controller owns the car, including speed/soc/mileage the app may not write.
 *
 * Started/stopped by [EmulatorInstaller] together with the rest of the emulation; when the
 * toggle is off nothing here exists.
 */
class EmulatorBridge(
    private val model: EmulatorCarModel,
    private val context: Context,
    private val port: Int = DEFAULT_PORT,
) {

    private val server = PanelServer(port)
    private val clients = java.util.concurrent.CopyOnWriteArrayList<PanelSocket>()
    private var pumpThread: Thread? = null

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        model.commandListener = { event ->
            broadcast(
                JSONObject()
                    .put("type", "command")
                    .put("dev", event.dev)
                    .put("fid", event.fid)
                    .put("raw", event.raw)
                    .put("result", event.result.name),
            )
        }
        server.start(NANO_START_TIMEOUT, true)
        pumpThread = Thread({ deltaPump() }, "emulator-bridge-pump").apply {
            isDaemon = true
            start()
        }
        running = true
        Log.i(TAG, "bridge serving on port=$port url=${panelUrl()}")
    }

    fun stop() {
        if (!running) return
        model.commandListener = null
        running = false
        pumpThread?.interrupt()
        pumpThread = null
        server.stop()
        clients.clear()
        Log.i(TAG, "bridge stopped")
    }

    // ------------------------------------------------------------ delta pump

    /**
     * Diffs the store against the last sent snapshot once per tick. One loop, plain thread —
     * no coroutine machinery for a sleep-diff-broadcast cycle.
     */
    private fun deltaPump() {
        val lastSent = HashMap<String, Double>(model.snapshot())
        while (running && !Thread.currentThread().isInterrupted) {
            try {
                Thread.sleep(PUMP_TICK_MS)
            } catch (_: InterruptedException) {
                return
            }
            // keepalive first: a static car sends no deltas, and without traffic the socket
            // hits the NanoHTTPD read timeout (~5 s) and drops — that was the blink.
            pingClients()
            val changed = JSONObject()
            for ((field, value) in model.snapshot()) {
                if (lastSent[field] == value) continue
                lastSent[field] = value
                changed.put(field, value)
            }
            if (changed.length() > 0) {
                broadcast(JSONObject().put("type", "delta").put("v", changed))
            }
        }
    }

    /** Pings every open panel: browsers answer pongs automatically, keeping sockets alive. */
    private fun pingClients() {
        for (client in clients.toList()) {
            runCatching {
                if (client.isOpen) {
                    client.ping(KEEPALIVE_PAYLOAD)
                } else {
                    clients.remove(client)
                }
            }.onFailure {
                clients.remove(client)
            }
        }
    }

    /** Sends [json] to every open panel; dead sockets are dropped silently. */
    private fun broadcast(json: JSONObject) {
        val text = json.toString()
        for (client in clients) {
            runCatching {
                if (!client.isOpen) {
                    clients.remove(client)
                } else {
                    client.send(text)
                }
            }.onFailure {
                clients.remove(client)
                Log.w(TAG, "broadcast dropped a dead panel: ${it.message}")
            }
        }
    }

    // ------------------------------------------------------------ server

    /**
     * The NanoWSD server: non-upgrade requests get the panel page, WebSocket upgrades become
     * [PanelSocket]s. Same port for both, so the QR code carries one URL.
     */
    private inner class PanelServer(port: Int) : NanoWSD(port) {

        override fun serveHttp(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response = when (session.uri) {
            "/", "/index.html" -> serveAsset("emulator/index.html", "text/html; charset=utf-8")
            else -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "not found")
        }

        override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): WebSocket = PanelSocket(handshake)

        private fun serveAsset(path: String, mime: String): NanoHTTPD.Response {
            val stream: InputStream = context.assets.open(path)
            return NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, mime, stream)
        }
    }

    /** One connected panel. */
    private inner class PanelSocket(handshake: NanoHTTPD.IHTTPSession) : WebSocket(handshake) {

        override fun onOpen() {
            clients.add(this)
            runCatching {
                send(
                    JSONObject()
                        .put("type", "hello")
                        .put("catalog", catalogJson())
                        .put("snapshot", snapshotJson())
                        .toString(),
                )
            }
        }

        override fun onMessage(message: NanoWSD.WebSocketFrame) {
            val json = runCatching { JSONObject(message.textPayload) }.getOrElse {
                send(JSONObject().put("type", "error").put("message", "bad json").toString())
                return
            }
            when (json.optString("type")) {
                "set" -> handleSet(json)
                "policy" -> handlePolicy(json)
                "save" -> handleSave()
                else -> send(JSONObject().put("type", "error").put("message", "unknown verb").toString())
            }
        }

        /** {"type":"set","v":{field:value,...}} — the controller writes the car. */
        private fun handleSet(json: JSONObject) {
            val values = json.optJSONObject("v") ?: JSONObject()
            val applied = JSONObject()
            val refused = JSONArray()
            for (field in values.keys()) {
                val value = values.optDouble(field, Double.NaN)
                if (value.isNaN()) {
                    refused.put(field)
                    continue
                }
                if (model.setSemantic(field, value)) applied.put(field, value) else refused.put(field)
            }
            send(
                JSONObject()
                    .put("type", "ack")
                    .put("applied", applied)
                    .put("refused", refused)
                    .toString(),
            )
        }

        /** {"type":"policy","refuse":true} — the car starts refusing every app-side write. */
        private fun handlePolicy(json: JSONObject) {
            val refuse = json.optBoolean("refuse", false)
            model.commandPolicy = if (refuse) {
                { _, _, _ -> false }
            } else {
                null
            }
            send(JSONObject().put("type", "ack").put("policy", refuse).toString())
        }

        /** {"type":"save"} — persist the model snapshot; it reloads at the next app start. */
        private fun handleSave() {
            EmulatorPrefs.saveModelState(context, model.snapshot())
            send(JSONObject().put("type", "ack").put("saved", true).toString())
        }

        override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            clients.remove(this)
        }

        override fun onPong(message: NanoWSD.WebSocketFrame?) = Unit

        override fun onException(exception: IOException?) {
            Log.w(TAG, "panel socket error: ${exception?.message}")
            clients.remove(this)
        }

        private fun catalogJson(): JSONArray {
            val array = JSONArray()
            for (entry in model.fieldCatalog()) {
                array.put(
                    JSONObject()
                        .put("field", entry.field)
                        .put("device", entry.device)
                        .put("fid", entry.fid)
                        .put("transact", entry.transact)
                        .put("decoder", entry.decoder)
                        .put("scale", entry.scale),
                    // TODO(описания полей): пробросить entry.description, когда он появится
                    //  в FieldCatalogEntry (см. TODO у fieldCatalog() в EmulatorCarModel)
                )
            }
            return array
        }

        private fun snapshotJson(): JSONObject {
            val json = JSONObject()
            for ((field, value) in model.snapshot()) json.put(field, value)
            return json
        }
    }

    companion object {
        private const val TAG = "EmulatorBridge"

        /** Uncommon port, fixed — the QR code and the settings row both name it. */
        const val DEFAULT_PORT = 8765

        private const val NANO_START_TIMEOUT = 5_000
        private const val PUMP_TICK_MS = 500L
        private val KEEPALIVE_PAYLOAD = ByteArray(0)

        /** http://&lt;lan-ip&gt;:[port] — what the QR code and the settings row print. Null offline. */
        fun panelUrl(): String? = localIpv4()?.let { "http://$it:$DEFAULT_PORT" }

        /** First non-loopback IPv4 of this device — the address the panel URL points at. */
        fun localIpv4(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .flatMap { it.inetAddresses.asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
        }.getOrNull()
    }
}
