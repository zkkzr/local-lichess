package com.zkkzr.locallichess

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side
import org.json.JSONArray
import org.json.JSONObject

class Game(val gid: Int, val white: String, val black: String) {
    val board = Board()
    val moves = ArrayList<String>()
    val fens = ArrayList<String>()
    val lasts = ArrayList<Pair<String, String>>()
    var result: String? = null
    var reason: String? = null
    var drawOffer: String? = null
    var takebackOffer: String? = null

    init {
        fens.add(ChessUtil.fenOf(board))
    }

    fun turn(): String = if (board.sideToMove == Side.WHITE) "white" else "black"

    fun play(uci: String): Boolean {
        val move = ChessUtil.parseMove(board, uci) ?: return false
        moves.add(ChessUtil.san(board, move))
        board.doMove(move)
        fens.add(ChessUtil.fenOf(board))
        lasts.add(Pair(ChessUtil.name(move.from), ChessUtil.name(move.to)))
        drawOffer = null
        takebackOffer = null
        val outcome = ChessUtil.outcome(board)
        if (outcome != null) {
            if (outcome.winner == null) finishDraw(outcome.reason) else finish(outcome.winner, outcome.reason)
        }
        return true
    }

    fun finish(winner: String, why: String) {
        result = winner.replaceFirstChar { it.uppercase() } + " won"
        reason = why
        drawOffer = null
        takebackOffer = null
    }

    fun finishDraw(why: String) {
        result = "Draw"
        reason = why
        drawOffer = null
        takebackOffer = null
    }

    fun takebackPlies(role: String): Int {
        val plies = if (turn() != role) 1 else 2
        return if (moves.size >= plies) plies else 0
    }

    fun undo(plies: Int) {
        repeat(plies) {
            board.undoMove()
            moves.removeAt(moves.size - 1)
            fens.removeAt(fens.size - 1)
            lasts.removeAt(lasts.size - 1)
        }
        drawOffer = null
        takebackOffer = null
    }

    fun snapshot(): JSONObject {
        val dests = JSONObject()
        if (result == null) {
            val map = LinkedHashMap<String, LinkedHashSet<String>>()
            for (move in board.legalMoves()) {
                map.getOrPut(ChessUtil.name(move.from)) { LinkedHashSet() }.add(ChessUtil.name(move.to))
            }
            for ((from, targets) in map) dests.put(from, JSONArray(targets))
        }
        val lastArray = JSONArray()
        for (last in lasts) lastArray.put(JSONArray(listOf(last.first, last.second)))
        return JSONObject()
            .put("gid", gid)
            .put("fen", fens[fens.size - 1])
            .put("turn", turn())
            .put("dests", dests)
            .put("moves", JSONArray(moves))
            .put("fens", JSONArray(fens))
            .put("lasts", lastArray)
            .put("result", result ?: JSONObject.NULL)
            .put("reason", reason ?: JSONObject.NULL)
            .put("drawOffer", drawOffer ?: JSONObject.NULL)
            .put("takebackOffer", takebackOffer ?: JSONObject.NULL)
    }
}
