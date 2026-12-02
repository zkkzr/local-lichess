package com.zkkzr.locallichess

import fi.iki.elonen.NanoWSD
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class Challenge(val from: String, val to: String, val color: String)

class Eval(val cp: Int?, val mate: Int?, val best: String?, val bestSan: String?)

class LineInfo(val uci: String, val san: String, val cp: Int?, val mate: Int?)

class LinesEntry(val lines: List<LineInfo>, val eval: Eval)

class Hub(
    private val engineProvider: () -> Engine,
    private val leaveIdleMs: Long = 15_000,
    private val leaveGameMs: Long = 90_000,
) {
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "hub").apply { isDaemon = true } }
    private val engineExec = Executors.newCachedThreadPool { r -> Thread(r, "engine").apply { isDaemon = true } }
    private val clients = LinkedHashMap<String, MutableSet<NanoWSD.WebSocket>>()
    private val players = ArrayList<String>()
    private val onlineIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val leaving = HashMap<String, ScheduledFuture<*>>()
    private var game: Game? = null
    private var gidCounter = 0
    private var challenge: Challenge? = null
    private val evalCache = ConcurrentHashMap<String, Eval>()
    private val linesCache = ConcurrentHashMap<String, LinesEntry>()
    private val engineLock = Any()
    private var engine: Engine? = null

    init {
        exec.scheduleWithFixedDelay({ pingAll() }, 15, 15, TimeUnit.SECONDS)
    }

    fun shutdown() {
        exec.shutdownNow()
        engineExec.shutdownNow()
        synchronized(engineLock) { engine?.close() }
    }

    fun onConnect(cid: String, ws: NanoWSD.WebSocket) = exec.execute {
        leaving.remove(cid)?.cancel(false)
        if (cid !in players && players.size < 2) players.add(cid)
        clients.getOrPut(cid) { LinkedHashSet() }.add(ws)
        onlineIds.add(cid)
        push()
    }

    fun onDisconnect(cid: String, ws: NanoWSD.WebSocket) = exec.execute {
        val sockets = clients[cid]
        if (sockets != null) {
            sockets.remove(ws)
            if (sockets.isEmpty()) {
                onlineIds.remove(cid)
                onGone(cid)
            }
        }
        push()
    }

    fun onMessage(cid: String, text: String) = exec.execute {
        val msg = try {
            JSONObject(text)
        } catch (e: JSONException) {
            return@execute
        }
        when (msg.optString("t")) {
            "eval" -> job(cid) { onEval(cid, msg) }
            "lines" -> job(cid) { onLines(cid, msg) }
            "analyse_game" -> job(cid) { onAnalyseGame(cid, msg) }
            "start" -> { onStart(cid, msg); push() }
            "accept" -> { onAccept(cid); push() }
            "decline" -> { onDecline(cid); push() }
            "cancel" -> { onCancel(cid); push() }
            "move" -> { onMove(cid, msg); push() }
            "resign" -> { onResign(cid); push() }
            "draw" -> { onDraw(cid); push() }
            "draw_decline" -> { onDrawDecline(cid); push() }
            "takeback" -> { onTakeback(cid); push() }
            "takeback_decline" -> { onTakebackDecline(cid); push() }
        }
    }

    private fun online(cid: String): Boolean = clients[cid]?.isNotEmpty() == true

    private fun active(): Boolean = game?.result == null && game != null

    private fun role(cid: String): String {
        val g = game ?: return "none"
        return when (cid) {
            g.white -> "white"
            g.black -> "black"
            else -> "none"
        }
    }

    private fun opponent(cid: String): String? = players.firstOrNull { it != cid }

    private fun view(cid: String): JSONObject {
        var g = game
        if (g != null && g.result != null && cid in players && role(cid) == "none") g = null
        val ch = challenge
        return JSONObject()
            .put("t", "state")
            .put("isPlayer", cid in players)
            .put("opponentOnline", players.any { it != cid && online(it) })
            .put("role", role(cid))
            .put("game", g?.snapshot() ?: JSONObject.NULL)
            .put("incoming", ch != null && ch.to == cid)
            .put("pending", ch != null && ch.from == cid)
    }

    private fun safeSend(ws: NanoWSD.WebSocket, data: String) {
        try {
            ws.send(data)
        } catch (e: IOException) {
        }
    }

    private fun push() {
        for ((cid, sockets) in clients) {
            val data = view(cid).toString()
            for (ws in sockets.toList()) safeSend(ws, data)
        }
    }

    private fun pingAll() {
        for (sockets in clients.values) {
            for (ws in sockets.toList()) {
                try {
                    ws.ping(ByteArray(0))
                } catch (e: Exception) {
                }
            }
        }
    }

    private fun sendTo(cid: String, payload: JSONObject) = exec.execute {
        val data = payload.toString()
        for (ws in clients[cid]?.toList() ?: emptyList()) safeSend(ws, data)
    }

    private fun onGone(cid: String) {
        if (cid !in players) {
            clients.remove(cid)
            return
        }
        val delay = if (active() && role(cid) != "none") leaveGameMs else leaveIdleMs
        leaving.remove(cid)?.cancel(false)
        leaving[cid] = exec.schedule({ leaveAfter(cid) }, delay, TimeUnit.MILLISECONDS)
    }

    private fun leaveAfter(cid: String) {
        leaving.remove(cid)
        if (!online(cid)) removePlayer(cid)
    }

    private fun removePlayer(cid: String) {
        if (cid !in players) return
        players.remove(cid)
        clients.remove(cid)
        val ch = challenge
        if (ch != null && (ch.from == cid || ch.to == cid)) challenge = null
        val g = game
        if (g != null && g.result == null && (g.white == cid || g.black == cid)) {
            g.finish(if (g.white == cid) "black" else "white", "abandonment")
        }
        for (other in clients.keys.toList()) {
            if (players.size >= 2) break
            if (other !in players && online(other)) players.add(other)
        }
        if (players.isEmpty()) {
            game = null
            challenge = null
        }
        push()
    }

    private fun begin() {
        val c = challenge ?: return
        val color = if (c.color == "random") (if (Random.nextBoolean()) "white" else "black") else c.color
        gidCounter += 1
        game = if (color == "white") Game(gidCounter, c.from, c.to) else Game(gidCounter, c.to, c.from)
        challenge = null
    }

    private fun onStart(cid: String, msg: JSONObject) {
        val other = opponent(cid)
        if (cid !in players || other == null || !online(other)) return
        if (active()) return
        val ch = challenge
        if (ch != null && ch.to == cid) {
            begin()
            return
        }
        val color = msg.optString("color", "random").let { if (it == "white" || it == "black") it else "random" }
        challenge = Challenge(cid, other, color)
    }

    private fun onAccept(cid: String) {
        val ch = challenge
        if (ch != null && ch.to == cid && !active()) begin()
    }

    private fun onDecline(cid: String) {
        val ch = challenge
        if (ch != null && ch.to == cid) {
            challenge = null
            sendTo(ch.from, JSONObject().put("t", "declined"))
        }
    }

    private fun onCancel(cid: String) {
        val ch = challenge
        if (ch != null && ch.from == cid) challenge = null
    }

    private fun onMove(cid: String, msg: JSONObject) {
        val g = game ?: return
        if (g.result != null) return
        val turnId = if (g.turn() == "white") g.white else g.black
        if (cid != turnId) return
        val from = msg.optString("from")
        val to = msg.optString("to")
        if (from.length != 2 || to.length != 2) return
        g.play(from + to + msg.optString("promotion", ""))
    }

    private fun onResign(cid: String) {
        val g = game ?: return
        val role = role(cid)
        if (g.result != null || role == "none") return
        g.finish(if (role == "white") "black" else "white", "resignation")
    }

    private fun onDraw(cid: String) {
        val g = game ?: return
        val role = role(cid)
        if (g.result != null || role == "none") return
        val offer = g.drawOffer
        if (offer == null) g.drawOffer = role
        else if (offer != role) g.finishDraw("agreement")
    }

    private fun onDrawDecline(cid: String) {
        val g = game ?: return
        val role = role(cid)
        val offer = g.drawOffer
        if (g.result != null || role == "none" || offer == null) return
        g.drawOffer = null
        if (offer != role) sendTo(if (offer == "white") g.white else g.black, JSONObject().put("t", "draw_declined"))
    }

    private fun onTakeback(cid: String) {
        val g = game ?: return
        val role = role(cid)
        if (g.result != null || role == "none") return
        val offer = g.takebackOffer
        if (offer == null) {
            if (g.takebackPlies(role) > 0) g.takebackOffer = role
        } else if (offer != role) {
            val plies = g.takebackPlies(offer)
            if (plies > 0) g.undo(plies) else g.takebackOffer = null
        }
    }

    private fun onTakebackDecline(cid: String) {
        val g = game ?: return
        val role = role(cid)
        val offer = g.takebackOffer
        if (g.result != null || role == "none" || offer == null) return
        g.takebackOffer = null
        if (offer != role) sendTo(if (offer == "white") g.white else g.black, JSONObject().put("t", "takeback_declined"))
    }

    private fun job(cid: String, block: () -> Unit) {
        engineExec.execute {
            try {
                block()
            } catch (e: EngineUnavailable) {
                sendTo(cid, JSONObject().put("t", "eval_error").put("message", e.message ?: "Stockfish is not available"))
            } catch (e: Exception) {
                sendTo(cid, JSONObject().put("t", "eval_error").put("message", "Stockfish failed: ${e.message}"))
            }
        }
    }

    private fun currentEngine(): Engine = synchronized(engineLock) {
        engine ?: engineProvider().also { engine = it }
    }

    private fun analyseFen(fen: String, multipv: Int, depth: Int, timeMs: Long): List<EngineLine> =
        synchronized(engineLock) { currentEngine().analyse(fen, multipv, depth, timeMs) }

    private fun terminal(board: com.github.bhlangonijr.chesslib.Board): Eval? = when {
        board.isMated -> Eval(null, 0, null, null)
        board.isStaleMate || ChessUtil.insufficientMaterial(board) -> Eval(0, null, null, null)
        else -> null
    }

    private fun evaluate(fen: String, depth: Int, timeMs: Long): Eval {
        val board = ChessUtil.boardFrom(fen) ?: throw IllegalArgumentException("bad fen")
        val key = ChessUtil.fenOf(board)
        evalCache[key]?.let { return it }
        val result = terminal(board) ?: run {
            val top = analyseFen(key, 1, depth, timeMs).firstOrNull()
            if (top == null) {
                Eval(0, null, null, null)
            } else {
                val best = top.pv.firstOrNull()
                val move = best?.let { ChessUtil.parseMove(board, it) }
                Eval(top.cp, top.mate, best, move?.let { ChessUtil.san(board, it) })
            }
        }
        evalCache[key] = result
        return result
    }

    private fun evalJson(e: Eval): JSONObject =
        JSONObject().put("cp", e.cp ?: JSONObject.NULL).put("mate", e.mate ?: JSONObject.NULL)

    private fun onEval(cid: String, msg: JSONObject) {
        val fen = msg.optString("fen")
        val result = evaluate(fen, 16, 2000)
        sendTo(cid, evalJson(result).put("t", "eval").put("fen", fen))
    }

    private fun onLines(cid: String, msg: JSONObject) {
        val fen = msg.optString("fen")
        val board = ChessUtil.boardFrom(fen) ?: return
        val key = ChessUtil.fenOf(board)
        var entry = linesCache[key]
        if (entry == null) {
            val over = terminal(board)
            entry = if (over != null) {
                LinesEntry(emptyList(), over)
            } else {
                val found = analyseFen(key, 3, 16, 2000)
                val lines = found.filter { it.pv.isNotEmpty() }.map {
                    LineInfo(it.pv[0], ChessUtil.variationSan(key, it.pv.take(10)), it.cp, it.mate)
                }
                val top = found.firstOrNull()
                val eval = if (top != null) {
                    val move = top.pv.firstOrNull()?.let { ChessUtil.parseMove(board, it) }
                    Eval(top.cp, top.mate, top.pv.firstOrNull(), move?.let { ChessUtil.san(board, it) })
                } else {
                    Eval(0, null, null, null)
                }
                if (top != null) evalCache[key] = eval
                LinesEntry(lines, eval)
            }
            linesCache[key] = entry
        }
        val array = JSONArray()
        for (line in entry.lines) {
            array.put(
                JSONObject()
                    .put("uci", line.uci)
                    .put("san", line.san)
                    .put("cp", line.cp ?: JSONObject.NULL)
                    .put("mate", line.mate ?: JSONObject.NULL)
            )
        }
        sendTo(cid, JSONObject().put("t", "lines").put("fen", fen).put("lines", array).put("eval", evalJson(entry.eval)))
    }

    private fun onAnalyseGame(cid: String, msg: JSONObject) {
        val fens = msg.optJSONArray("fens") ?: return
        val gid = msg.opt("gid") ?: JSONObject.NULL
        val total = fens.length()
        if (total == 0 || total > 800) return
        val list = (0 until total).map { fens.optString(it) }
        if (list.any { ChessUtil.boardFrom(it) == null }) return
        for ((i, fen) in list.withIndex()) {
            if (!onlineIds.contains(cid)) return
            val result = evaluate(fen, 14, 1000)
            sendTo(
                cid,
                evalJson(result)
                    .put("t", "analysis_progress")
                    .put("gid", gid)
                    .put("i", i)
                    .put("total", total)
                    .put("best", result.best ?: JSONObject.NULL)
                    .put("bestSan", result.bestSan ?: JSONObject.NULL)
            )
        }
        sendTo(cid, JSONObject().put("t", "analysis_done").put("gid", gid))
    }
}
