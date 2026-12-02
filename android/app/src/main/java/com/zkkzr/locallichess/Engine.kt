package com.zkkzr.locallichess

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException

class EngineUnavailable(message: String) : Exception(message)

class EngineLine(val pv: List<String>, val cp: Int?, val mate: Int?)

interface Engine {
    fun analyse(fen: String, multipv: Int, depth: Int, timeMs: Long): List<EngineLine>
    fun close()
}

class UciEngine(private val command: List<String>) : Engine {
    private var process: Process? = null
    private var reader: BufferedReader? = null
    private var writer: BufferedWriter? = null

    private fun isRunning(candidate: Process?): Boolean {
        if (candidate == null) return false
        return try {
            candidate.exitValue()
            false
        } catch (e: IllegalThreadStateException) {
            true
        }
    }

    private fun send(line: String) {
        val out = writer ?: throw IOException("engine is not running")
        out.write(line)
        out.write("\n")
        out.flush()
    }

    private fun readLine(): String {
        val input = reader ?: throw IOException("engine is not running")
        return input.readLine() ?: throw IOException("engine closed the connection")
    }

    private fun waitFor(token: String) {
        while (!readLine().startsWith(token)) {
        }
    }

    private fun ensureStarted() {
        if (isRunning(process)) return
        val started = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: IOException) {
            throw EngineUnavailable("Could not start Stockfish: ${e.message}")
        }
        process = started
        reader = started.inputStream.bufferedReader()
        writer = started.outputStream.bufferedWriter()
        send("uci")
        waitFor("uciok")
        send("isready")
        waitFor("readyok")
    }

    @Synchronized
    override fun analyse(fen: String, multipv: Int, depth: Int, timeMs: Long): List<EngineLine> {
        try {
            ensureStarted()
            val whiteToMove = fen.split(" ").getOrNull(1) != "b"
            val sign = if (whiteToMove) 1 else -1
            send("setoption name MultiPV value $multipv")
            send("position fen $fen")
            send("go depth $depth movetime $timeMs")
            val found = java.util.TreeMap<Int, EngineLine>()
            while (true) {
                val line = readLine()
                if (line.startsWith("bestmove")) break
                if (!line.startsWith("info")) continue
                val tokens = line.split(" ")
                val scoreAt = tokens.indexOf("score")
                val pvAt = tokens.indexOf("pv")
                if (scoreAt < 0 || pvAt < 0 || scoreAt + 2 >= tokens.size) continue
                val value = tokens[scoreAt + 2].toIntOrNull() ?: continue
                val index = tokens.indexOf("multipv").let { if (it >= 0) tokens[it + 1].toIntOrNull() ?: 1 else 1 }
                val moves = tokens.subList(pvAt + 1, tokens.size)
                val entry = when (tokens[scoreAt + 1]) {
                    "cp" -> EngineLine(moves, value * sign, null)
                    "mate" -> EngineLine(moves, null, value * sign)
                    else -> continue
                }
                found[index] = entry
            }
            return found.values.toList()
        } catch (e: IOException) {
            close()
            throw EngineUnavailable("Stockfish stopped: ${e.message}")
        }
    }

    @Synchronized
    override fun close() {
        try {
            process?.destroy()
        } catch (e: Exception) {
        }
        process = null
        reader = null
        writer = null
    }
}
