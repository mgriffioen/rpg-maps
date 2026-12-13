package com.rpgmaps.tabletop.display.lan

import android.content.Context
import android.util.Log
import com.rpgmaps.tabletop.display.protocol.PING_JSON
import com.rpgmaps.tabletop.display.protocol.PONG_JSON
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.newFixedLengthResponse
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tiny web server that hands out the player view and streams state to it.
 *
 * Routes:
 * ```
 * GET /              the receiver page (assets/receiver/index.html)
 * GET /image?rev=N   the current map render as JPEG
 * GET /effects?rev=N the current map's effects bundle (.mapfx JSON), if any
 * GET /health        plain-text OK, handy when a TV browser shows nothing
 * (websocket upgrade on any path)  the live state channel
 * ```
 *
 * The same HTML is used by the Chromecast receiver, so there is exactly one
 * implementation of the player view to keep correct.
 */
class LanServer(
    private val context: Context,
    port: Int,
    private val onClientCountChanged: (Int) -> Unit,
    private val onClientMessage: (String) -> Unit,
) : NanoWSD(port) {

    private val clients = CopyOnWriteArrayList<StateSocket>()

    @Volatile
    private var image: ByteArray? = null

    @Volatile
    private var imageMime: String = "image/jpeg"

    @Volatile
    private var imageRevision: Int = 0

    /** The effects bundle and the image revision it belongs to, or null. */
    @Volatile
    private var effects: Pair<Int, ByteArray>? = null

    val clientCount: Int get() = clients.size

    fun setImage(revision: Int, bytes: ByteArray, mime: String) {
        image = bytes
        imageMime = mime
        imageRevision = revision
        // A new image means a new map: its effects, if any, follow separately.
        if (effects?.first != revision) effects = null
    }

    fun setEffects(revision: Int, bundle: ByteArray) {
        effects = revision to bundle
    }

    /** Sends one JSON message to every connected player view. */
    fun broadcast(json: String) {
        for (client in clients) {
            try {
                client.sendJson(json)
            } catch (e: IOException) {
                Log.d(TAG, "dropping dead client", e)
                clients.remove(client)
                onClientCountChanged(clients.size)
            }
        }
    }

    /** Keeps NAT table entries and idle sockets alive between combat rounds. */
    fun pingAll() {
        for (client in clients) {
            try {
                client.sendPing()
            } catch (e: IOException) {
                clients.remove(client)
                onClientCountChanged(clients.size)
            }
        }
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = StateSocket(handshake)

    override fun serveHttp(session: IHTTPSession): Response = when (session.uri) {
        "/", "/index.html" -> serveReceiverPage()
        "/image" -> serveImage(session.parameters["rev"]?.firstOrNull())
        "/effects" -> serveEffects()
        "/health" -> newFixedLengthResponse(Response.Status.OK, "text/plain", "OK")
        else -> newFixedLengthResponse(
            Response.Status.NOT_FOUND,
            "text/plain",
            "Not found. Open / for the player view.",
        )
    }

    private fun serveReceiverPage(): Response = try {
        val html = context.assets.open(RECEIVER_ASSET).use { it.readBytes() }
        newFixedLengthResponse(
            Response.Status.OK,
            "text/html; charset=utf-8",
            ByteArrayInputStream(html),
            html.size.toLong(),
        ).apply {
            // The page is tiny and changes with every app build.
            addHeader("Cache-Control", "no-store")
        }
    } catch (e: IOException) {
        Log.e(TAG, "receiver asset missing", e)
        newFixedLengthResponse(
            Response.Status.INTERNAL_ERROR,
            "text/plain",
            "Player view asset is missing from the app.",
        )
    }

    private fun serveImage(requestedRev: String?): Response {
        val bytes = image
        // A request for an older map's image must not be answered with the
        // current one: the reply is cached under the older address.
        if (bytes == null || (requestedRev != null && requestedRev != imageRevision.toString())) {
            return newFixedLengthResponse(
                Response.Status.NOT_FOUND,
                "text/plain",
                "That map is no longer being displayed.",
            ).apply { addHeader("Cache-Control", "no-store") }
        }
        return newFixedLengthResponse(
            Response.Status.OK,
            imageMime,
            ByteArrayInputStream(bytes),
            bytes.size.toLong(),
        ).apply {
            // Cached, so a reconnect does not download the map again. Safe only
            // because the address also carries LanSink's per-launch key:
            // revisions restart at 1 whenever the app does, and with the
            // revision alone the TV once showed last session's map 1 for
            // this session's.
            addHeader("Cache-Control", "public, max-age=86400, immutable")
            addHeader("X-Map-Revision", imageRevision.toString())
        }
    }

    private fun serveEffects(): Response {
        val (revision, bytes) = effects ?: return newFixedLengthResponse(
            Response.Status.NOT_FOUND,
            "text/plain",
            "This map has no effects.",
        )
        return newFixedLengthResponse(
            Response.Status.OK,
            "application/json; charset=utf-8",
            ByteArrayInputStream(bytes),
            bytes.size.toLong(),
        ).apply {
            // Not cached: revisions restart at 1 whenever the app does, so the
            // same address can mean a different map in the next session.
            addHeader("Cache-Control", "no-store")
            addHeader("X-Map-Revision", revision.toString())
        }
    }

    inner class StateSocket(handshake: IHTTPSession) : WebSocket(handshake) {

        /**
         * NanoWSD's send is not thread-safe, and this socket is written to from
         * several places at once: fog strokes from the main thread, the
         * viewport pump and full-state pushes from background coroutines, and
         * the keepalive from its own job. Without this lock those frames
         * interleave on the wire and the browser drops the connection.
         */
        private val writeLock = Any()

        fun sendJson(json: String) = synchronized(writeLock) { send(json) }

        fun sendPing() = synchronized(writeLock) { ping(PING_PAYLOAD) }

        override fun onOpen() {
            clients.add(this)
            onClientCountChanged(clients.size)
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            clients.remove(this)
            onClientCountChanged(clients.size)
        }

        override fun onMessage(message: WebSocketFrame) {
            val payload = message.textPayload
            // Keepalive is a transport concern, so it is answered here rather
            // than travelling up to the sink and back.
            if (payload == PING_JSON) {
                try {
                    sendJson(PONG_JSON)
                } catch (e: IOException) {
                    Log.d(TAG, "pong failed", e)
                }
                return
            }
            onClientMessage(payload)
        }

        override fun onPong(pong: WebSocketFrame) = Unit

        override fun onException(exception: IOException) {
            Log.d(TAG, "websocket error", exception)
            clients.remove(this)
            onClientCountChanged(clients.size)
        }
    }

    override fun stop() {
        for (client in clients) {
            runCatching { client.close(WebSocketFrame.CloseCode.GoingAway, "server stopping", false) }
        }
        clients.clear()
        super.stop()
    }

    companion object {
        private const val TAG = "LanServer"
        private const val RECEIVER_ASSET = "receiver/index.html"
        private val PING_PAYLOAD = byteArrayOf(0x9)

        /**
         * No socket read timeout. NanoHTTPD's 5 s default would tear down an
         * idle player view between encounters, which is exactly when nobody is
         * looking and nobody would notice until the map stopped updating.
         */
        const val NO_READ_TIMEOUT = 0
    }
}
