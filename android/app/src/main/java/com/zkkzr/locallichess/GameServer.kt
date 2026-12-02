package com.zkkzr.locallichess

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

interface AssetSource {
    fun open(path: String): InputStream?
}

class GameServer(
    private val port: Int,
    private val assets: AssetSource,
    private val hub: Hub,
    private val addressText: () -> String,
) : NanoWSD(port) {

    private val mimeTypes = mapOf(
        "html" to "text/html",
        "js" to "text/javascript",
        "mjs" to "text/javascript",
        "css" to "text/css",
        "svg" to "image/svg+xml",
        "mp3" to "audio/mpeg",
        "json" to "application/json",
        "png" to "image/png",
    )

    fun begin() {
        start(40_000, false)
    }

    fun end() {
        stop()
        hub.shutdown()
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket {
        val id = handshake.parameters["id"]?.firstOrNull().orEmpty()
        return Socket(handshake, id)
    }

    private inner class Socket(handshake: IHTTPSession, val cid: String) : WebSocket(handshake) {
        override fun onOpen() {
            if (cid.isEmpty() || cid.length > 64) {
                try {
                    close(WebSocketFrame.CloseCode.PolicyViolation, "id", false)
                } catch (e: IOException) {
                }
                return
            }
            hub.onConnect(cid, this)
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            if (cid.isNotEmpty() && cid.length <= 64) hub.onDisconnect(cid, this)
        }

        override fun onMessage(message: WebSocketFrame) {
            message.setUnmasked()
            val text = message.textPayload ?: return
            if (cid.isNotEmpty()) hub.onMessage(cid, text)
        }

        override fun onPong(pong: WebSocketFrame?) {
        }

        override fun onException(exception: IOException?) {
        }
    }

    override fun serveHttp(session: IHTTPSession): Response {
        val uri = session.uri
        return when {
            uri == "/" -> asset("static/index.html")
            uri == "/api/status" -> status(session)
            uri == "/api/setup" -> json(Response.Status.FORBIDDEN, JSONObject().put("ok", false).put("error", "forbidden"))
            uri.startsWith("/static/") -> asset("static/" + uri.removePrefix("/static/"))
            else -> notFound()
        }
    }

    private fun notFound(): Response =
        NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "not found")

    private fun json(status: Response.IStatus, body: JSONObject): Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json", body.toString())

    private fun status(session: IHTTPSession): Response {
        val remote = session.remoteIpAddress ?: ""
        return json(
            Response.Status.OK,
            JSONObject()
                .put("configured", true)
                .put("mode", "android")
                .put("ssid", "local-lichess")
                .put("addr", addressText())
                .put("local", remote == "127.0.0.1" || remote == "0:0:0:0:0:0:0:1" || remote == "::1")
        )
    }

    private fun asset(path: String): Response {
        if (path.contains("..") || path.contains("\\")) return notFound()
        val bytes = try {
            assets.open(path)?.use { it.readBytes() }
        } catch (e: IOException) {
            null
        } ?: return notFound()
        val mime = mimeTypes[path.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"
        val response = NanoHTTPD.newFixedLengthResponse(
            Response.Status.OK,
            mime,
            ByteArrayInputStream(bytes),
            bytes.size.toLong()
        )
        response.addHeader("Cache-Control", "no-cache")
        return response
    }
}
