package com.zkkzr.locallichess

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Piece
import com.github.bhlangonijr.chesslib.PieceType
import com.github.bhlangonijr.chesslib.Side
import com.github.bhlangonijr.chesslib.Square
import com.github.bhlangonijr.chesslib.move.Move
import kotlin.math.abs

class Outcome(val winner: String?, val reason: String)

object ChessUtil {
    private fun letter(type: PieceType): String = when (type) {
        PieceType.KNIGHT -> "N"
        PieceType.BISHOP -> "B"
        PieceType.ROOK -> "R"
        PieceType.QUEEN -> "Q"
        PieceType.KING -> "K"
        else -> ""
    }

    fun name(square: Square): String = square.value().lowercase()

    fun fenOf(board: Board): String = board.getFen(true, true)

    fun boardFrom(fen: String): Board? {
        if (fen.split(" ").size < 4) return null
        return try {
            Board().also { it.loadFromFen(fen) }
        } catch (e: Exception) {
            null
        }
    }

    fun uci(move: Move): String {
        val promotion = move.promotion
        val suffix = if (promotion == Piece.NONE) "" else letter(promotion.pieceType).lowercase()
        return name(move.from) + name(move.to) + suffix
    }

    fun parseMove(board: Board, uci: String): Move? {
        if (uci.length < 4) return null
        val from = uci.substring(0, 2)
        val to = uci.substring(2, 4)
        val promotion = if (uci.length >= 5) uci[4].lowercaseChar().toString() else ""
        for (move in board.legalMoves()) {
            if (name(move.from) != from || name(move.to) != to) continue
            val promoted = move.promotion
            val letter = if (promoted == Piece.NONE) "" else letter(promoted.pieceType).lowercase()
            if (letter == promotion) return move
        }
        return null
    }

    fun san(board: Board, move: Move): String {
        val piece = board.getPiece(move.from)
        val type = piece.pieceType
        val from = name(move.from)
        val to = name(move.to)
        val capture = board.getPiece(move.to) != Piece.NONE || (type == PieceType.PAWN && from[0] != to[0])
        val text = StringBuilder()
        if (type == PieceType.KING && abs(from[0] - to[0]) == 2) {
            text.append(if (to[0] > from[0]) "O-O" else "O-O-O")
        } else if (type == PieceType.PAWN) {
            if (capture) text.append(from[0]).append('x')
            text.append(to)
            if (move.promotion != Piece.NONE) text.append('=').append(letter(move.promotion.pieceType))
        } else {
            text.append(letter(type))
            val others = board.legalMoves().filter {
                it != move && it.to == move.to && board.getPiece(it.from).pieceType == type
            }
            if (others.isNotEmpty()) {
                val sameFile = others.any { name(it.from)[0] == from[0] }
                val sameRank = others.any { name(it.from)[1] == from[1] }
                if (!sameFile) text.append(from[0])
                else if (!sameRank) text.append(from[1])
                else text.append(from)
            }
            if (capture) text.append('x')
            text.append(to)
        }
        board.doMove(move)
        text.append(if (board.isMated) "#" else if (board.isKingAttacked) "+" else "")
        board.undoMove()
        return text.toString()
    }

    fun variationSan(fen: String, moves: List<String>): String {
        val board = boardFrom(fen) ?: return ""
        val parts = fen.split(" ")
        var number = parts.getOrNull(5)?.toIntOrNull() ?: 1
        var white = board.sideToMove == Side.WHITE
        val out = ArrayList<String>()
        for ((i, uci) in moves.withIndex()) {
            val move = parseMove(board, uci) ?: break
            val text = san(board, move)
            if (white) out.add("$number. $text")
            else if (i == 0) out.add("$number... $text")
            else out.add(text)
            board.doMove(move)
            if (!white) number += 1
            white = !white
        }
        return out.joinToString(" ")
    }

    private fun insufficientFor(squares: List<Pair<Square, Piece>>, side: Side): Boolean {
        val mine = squares.filter { it.second.pieceSide == side }
        val theirs = squares.filter { it.second.pieceSide != side }
        fun has(type: PieceType) = mine.any { it.second.pieceType == type }
        if (has(PieceType.PAWN) || has(PieceType.ROOK) || has(PieceType.QUEEN)) return false
        if (has(PieceType.KNIGHT)) {
            val others = theirs.any {
                it.second.pieceType != PieceType.KING && it.second.pieceType != PieceType.QUEEN
            }
            return mine.size <= 2 && !others
        }
        if (has(PieceType.BISHOP)) {
            val bishops = squares.filter { it.second.pieceType == PieceType.BISHOP }
            val shades = bishops.map {
                val name = name(it.first)
                ((name[0] - 'a') + (name[1] - '1')) % 2
            }.toSet()
            val noPawns = squares.none { it.second.pieceType == PieceType.PAWN }
            val noKnights = squares.none { it.second.pieceType == PieceType.KNIGHT }
            return shades.size <= 1 && noPawns && noKnights
        }
        return true
    }

    fun insufficientMaterial(board: Board): Boolean {
        val squares = Square.values()
            .filter { it != Square.NONE }
            .map { Pair(it, board.getPiece(it)) }
            .filter { it.second != Piece.NONE }
        return insufficientFor(squares, Side.WHITE) && insufficientFor(squares, Side.BLACK)
    }

    fun outcome(board: Board): Outcome? {
        if (board.isMated) {
            return Outcome(if (board.sideToMove == Side.WHITE) "black" else "white", "checkmate")
        }
        if (board.isStaleMate) return Outcome(null, "stalemate")
        if (insufficientMaterial(board)) return Outcome(null, "insufficient material")
        if (board.halfMoveCounter >= 100) return Outcome(null, "50-move rule")
        if (board.isRepetition) return Outcome(null, "threefold repetition")
        return null
    }
}
