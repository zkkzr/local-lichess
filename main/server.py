import asyncio
import json
import logging
import os
import secrets
import shutil
import socket
import subprocess
from pathlib import Path

import chess
import chess.engine
from aiohttp import web, WSMsgType

BASE = Path(__file__).parent
log = logging.getLogger("local-lichess")
LEAVE_IDLE = 15
LEAVE_GAME = 90
LINES_LIMIT = chess.engine.Limit(depth=16, time=2)
GAME_LIMIT = chess.engine.Limit(depth=14, time=1)

CONTENT_TYPES = {
    ".html": "text/html",
    ".js": "text/javascript",
    ".mjs": "text/javascript",
    ".css": "text/css",
    ".svg": "image/svg+xml",
    ".mp3": "audio/mpeg",
    ".json": "application/json",
}

PORT = 3000
SSID = "local-lichess"
ADDR = "192.168.0.1"
LOCAL = ("127.0.0.1", "::1")

REASONS = {
    chess.Termination.CHECKMATE: "checkmate",
    chess.Termination.STALEMATE: "stalemate",
    chess.Termination.INSUFFICIENT_MATERIAL: "insufficient material",
    chess.Termination.SEVENTYFIVE_MOVES: "75-move rule",
    chess.Termination.FIVEFOLD_REPETITION: "fivefold repetition",
    chess.Termination.FIFTY_MOVES: "50-move rule",
    chess.Termination.THREEFOLD_REPETITION: "threefold repetition",
}


def find_stockfish():
    path = os.environ.get("STOCKFISH") or shutil.which("stockfish")
    if path:
        return path
    for candidate in ("/usr/bin/stockfish", "/usr/games/stockfish", "/usr/local/bin/stockfish"):
        if os.path.exists(candidate):
            return candidate
    return None


def wifi_iface():
    out = subprocess.run(
        ["nmcli", "-t", "-f", "DEVICE,TYPE", "device"],
        capture_output=True, text=True,
    ).stdout
    for line in out.splitlines():
        parts = line.split(":")
        if len(parts) >= 2 and parts[1] == "wifi":
            return parts[0]
    return None


def lan_addresses():
    found = []
    try:
        out = subprocess.run(
            ["ip", "-4", "-o", "addr", "show", "scope", "global"],
            capture_output=True, text=True,
        ).stdout
        for line in out.splitlines():
            parts = line.split()
            if len(parts) < 4 or parts[1].startswith(("docker", "br-", "veth", "virbr")):
                continue
            found.append(parts[3].split("/")[0])
    except OSError:
        pass
    if not found:
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
                probe.connect(("10.255.255.255", 1))
                found.append(probe.getsockname()[0])
        except OSError:
            pass
    return found


def start_hotspot(password):
    iface = wifi_iface()
    if not iface:
        raise RuntimeError("no wifi interface found")
    subprocess.run(["nmcli", "connection", "delete", SSID], capture_output=True)
    subprocess.run(
        [
            "nmcli", "connection", "add",
            "type", "wifi",
            "ifname", iface,
            "con-name", SSID,
            "autoconnect", "no",
            "ssid", SSID,
            "mode", "ap",
            "ipv4.method", "shared",
            "ipv4.addresses", f"{ADDR}/24",
            "wifi-sec.key-mgmt", "wpa-psk",
            "wifi-sec.psk", password,
        ],
        check=True, capture_output=True,
    )
    tweaks = [
        ("802-11-wireless-security.proto", "rsn"),
        ("802-11-wireless-security.pairwise", "ccmp"),
        ("802-11-wireless-security.group", "ccmp"),
        ("802-11-wireless-security.pmf", "disable"),
        ("802-11-wireless-security.wps-method", "disabled"),
    ]
    for key, value in tweaks:
        subprocess.run(
            ["nmcli", "connection", "modify", SSID, key, value],
            capture_output=True,
        )
    subprocess.run(["nmcli", "connection", "up", SSID], check=True, capture_output=True)


def stop_hotspot():
    subprocess.run(["nmcli", "connection", "down", SSID], capture_output=True)
    subprocess.run(["nmcli", "connection", "delete", SSID], capture_output=True)


class Game:
    def __init__(self, gid, white, black):
        self.gid = gid
        self.board = chess.Board()
        self.white = white
        self.black = black
        self.moves = []
        self.fens = [self.board.fen()]
        self.lasts = []
        self.result = None
        self.reason = None
        self.draw_offer = None
        self.takeback_offer = None

    def play(self, uci):
        move = chess.Move.from_uci(uci)
        if move not in self.board.legal_moves:
            return False
        self.moves.append(self.board.san(move))
        self.board.push(move)
        self.fens.append(self.board.fen())
        self.lasts.append([chess.square_name(move.from_square), chess.square_name(move.to_square)])
        self.draw_offer = None
        self.takeback_offer = None
        outcome = self.board.outcome()
        if outcome:
            reason = REASONS.get(outcome.termination, "rule")
            if outcome.winner is None:
                self.finish_draw(reason)
            else:
                self.finish("white" if outcome.winner else "black", reason)
        elif self.board.halfmove_clock >= 100:
            self.finish_draw(REASONS[chess.Termination.FIFTY_MOVES])
        elif self.board.is_repetition(3):
            self.finish_draw(REASONS[chess.Termination.THREEFOLD_REPETITION])
        return True

    def finish(self, winner, reason):
        self.result = f"{winner.capitalize()} won"
        self.reason = reason
        self.draw_offer = None
        self.takeback_offer = None

    def finish_draw(self, reason):
        self.result = "Draw"
        self.reason = reason
        self.draw_offer = None
        self.takeback_offer = None

    def takeback_plies(self, role):
        turn = "white" if self.board.turn else "black"
        plies = 1 if turn != role else 2
        return plies if len(self.moves) >= plies else 0

    def undo(self, plies):
        for _ in range(plies):
            self.board.pop()
            self.moves.pop()
            self.fens.pop()
            self.lasts.pop()
        self.draw_offer = None
        self.takeback_offer = None

    def snapshot(self):
        dests = {}
        if not self.result:
            for m in self.board.legal_moves:
                dests.setdefault(chess.square_name(m.from_square), []).append(
                    chess.square_name(m.to_square)
                )
        return {
            "gid": self.gid,
            "fen": self.board.fen(),
            "turn": "white" if self.board.turn else "black",
            "dests": dests,
            "moves": self.moves,
            "fens": self.fens,
            "lasts": self.lasts,
            "result": self.result,
            "reason": self.reason,
            "drawOffer": self.draw_offer,
            "takebackOffer": self.takeback_offer,
        }


class Hub:
    def __init__(self):
        self.clients = {}
        self.players = []
        self.game = None
        self.gid = 0
        self.challenge = None
        self.engine = None
        self.engine_lock = asyncio.Lock()
        self.cache = {}
        self.lines_cache = {}
        self.tasks = set()
        self.leaving = {}

    def online(self, cid):
        return bool(self.clients.get(cid))

    def opponent(self, cid):
        for p in self.players:
            if p != cid:
                return p
        return None

    def role(self, cid):
        if self.game:
            if self.game.white == cid:
                return "white"
            if self.game.black == cid:
                return "black"
        return "none"

    def view(self, cid):
        game = self.game
        if game and game.result and cid in self.players and self.role(cid) == "none":
            game = None
        return {
            "t": "state",
            "isPlayer": cid in self.players,
            "opponentOnline": any(self.online(p) for p in self.players if p != cid),
            "role": self.role(cid),
            "game": game.snapshot() if game else None,
            "incoming": bool(self.challenge and self.challenge["to"] == cid),
            "pending": bool(self.challenge and self.challenge["from"] == cid),
        }

    async def push(self):
        for cid, sockets in list(self.clients.items()):
            data = json.dumps(self.view(cid))
            for ws in list(sockets):
                try:
                    await ws.send_str(data)
                except ConnectionResetError:
                    sockets.discard(ws)

    async def direct(self, cid, payload):
        data = json.dumps(payload)
        for ws in list(self.clients.get(cid, ())):
            try:
                await ws.send_str(data)
            except ConnectionResetError:
                pass

    def cancel_leave(self, cid):
        task = self.leaving.pop(cid, None)
        if task:
            task.cancel()

    def on_gone(self, cid):
        if cid not in self.players:
            self.clients.pop(cid, None)
            return
        delay = LEAVE_GAME if self.active() and self.role(cid) != "none" else LEAVE_IDLE
        self.cancel_leave(cid)
        self.leaving[cid] = asyncio.create_task(self.leave_after(cid, delay))

    async def leave_after(self, cid, delay):
        try:
            await asyncio.sleep(delay)
        except asyncio.CancelledError:
            return
        self.leaving.pop(cid, None)
        if not self.online(cid):
            await self.remove_player(cid)

    async def remove_player(self, cid):
        if cid not in self.players:
            return
        self.players.remove(cid)
        self.clients.pop(cid, None)
        if self.challenge and cid in (self.challenge["from"], self.challenge["to"]):
            self.challenge = None
        g = self.game
        if g and not g.result and cid in (g.white, g.black):
            g.finish("black" if g.white == cid else "white", "abandonment")
        for other in list(self.clients):
            if len(self.players) >= 2:
                break
            if other not in self.players and self.online(other):
                self.players.append(other)
        if not self.players:
            self.game = None
            self.challenge = None
        await self.push()

    def begin(self):
        c = self.challenge
        color = c["color"]
        if color == "random":
            color = secrets.choice(["white", "black"])
        a, b = c["from"], c["to"]
        white, black = (a, b) if color == "white" else (b, a)
        self.gid += 1
        self.game = Game(self.gid, white, black)
        self.challenge = None

    def active(self):
        return bool(self.game and not self.game.result)

    async def on_start(self, cid, msg):
        other = self.opponent(cid)
        if cid not in self.players or other is None or not self.online(other):
            return
        if self.active():
            return
        if self.challenge and self.challenge["to"] == cid:
            self.begin()
            return
        color = msg.get("color", "random")
        if color not in ("white", "black", "random"):
            color = "random"
        self.challenge = {"from": cid, "to": other, "color": color}

    async def on_accept(self, cid):
        if self.challenge and self.challenge["to"] == cid and not self.active():
            self.begin()

    async def on_decline(self, cid):
        if self.challenge and self.challenge["to"] == cid:
            sender = self.challenge["from"]
            self.challenge = None
            await self.direct(sender, {"t": "declined"})

    async def on_cancel(self, cid):
        if self.challenge and self.challenge["from"] == cid:
            self.challenge = None

    async def on_move(self, cid, msg):
        g = self.game
        if not g or g.result:
            return
        turn_id = g.white if g.board.turn else g.black
        if cid != turn_id:
            return
        try:
            g.play(msg["from"] + msg["to"] + msg.get("promotion", ""))
        except (KeyError, ValueError, TypeError):
            return

    async def on_resign(self, cid):
        g = self.game
        role = self.role(cid)
        if not g or g.result or role == "none":
            return
        g.finish("black" if role == "white" else "white", "resignation")

    async def on_draw(self, cid):
        g = self.game
        role = self.role(cid)
        if not g or g.result or role == "none":
            return
        if g.draw_offer is None:
            g.draw_offer = role
        elif g.draw_offer != role:
            g.finish_draw("agreement")

    async def on_draw_decline(self, cid):
        g = self.game
        role = self.role(cid)
        if not g or g.result or role == "none" or g.draw_offer is None:
            return
        offerer = g.draw_offer
        g.draw_offer = None
        if offerer != role:
            target = g.white if offerer == "white" else g.black
            await self.direct(target, {"t": "draw_declined"})

    async def get_engine(self):
        if self.engine is None:
            path = find_stockfish()
            if path is None:
                raise FileNotFoundError("stockfish")
            log.info("starting stockfish: %s", path)
            _, self.engine = await chess.engine.popen_uci(path)
        return self.engine

    async def run_engine(self, board, limit, multipv=None):
        async with self.engine_lock:
            try:
                engine = await self.get_engine()
                if multipv:
                    return await engine.analyse(board, limit, multipv=multipv)
                return await engine.analyse(board, limit)
            except (chess.engine.EngineError, OSError):
                self.engine = None
                raise

    @staticmethod
    def score_fields(score):
        white = score.white()
        return {"cp": white.score(), "mate": white.mate()}

    @staticmethod
    def parse_board(fen):
        try:
            return chess.Board(fen)
        except (ValueError, TypeError):
            return None

    async def evaluate(self, board, limit):
        key = board.fen()
        cached = self.cache.get(key)
        if cached is not None:
            return cached
        if board.is_checkmate():
            result = {"cp": None, "mate": 0}
        elif board.is_game_over():
            result = {"cp": 0, "mate": None}
        else:
            info = await self.run_engine(board, limit)
            score = info.get("score")
            result = self.score_fields(score) if score is not None else {"cp": 0, "mate": None}
            pv = info.get("pv")
            if pv:
                result["best"] = pv[0].uci()
                result["bestSan"] = board.san(pv[0])
        self.cache[key] = result
        return result

    async def on_eval(self, cid, msg):
        board = self.parse_board(msg.get("fen"))
        if board is None:
            return
        result = await self.evaluate(board, LINES_LIMIT)
        await self.direct(
            cid, {"t": "eval", "fen": msg["fen"], "cp": result["cp"], "mate": result["mate"]}
        )

    async def on_lines(self, cid, msg):
        fen = msg.get("fen")
        board = self.parse_board(fen)
        if board is None:
            return
        key = board.fen()
        entry = self.lines_cache.get(key)
        if entry is None:
            if board.is_game_over():
                result = await self.evaluate(board, LINES_LIMIT)
                entry = {"lines": [], "eval": {"cp": result["cp"], "mate": result["mate"]}}
            else:
                infos = await self.run_engine(board, LINES_LIMIT, multipv=3)
                lines = []
                for info in infos:
                    pv = info.get("pv") or []
                    score = info.get("score")
                    if not pv or score is None:
                        continue
                    lines.append(
                        {
                            "uci": pv[0].uci(),
                            "san": board.variation_san(pv[:10]),
                            **self.score_fields(score),
                        }
                    )
                top = {"cp": lines[0]["cp"], "mate": lines[0]["mate"]} if lines else {"cp": 0, "mate": None}
                entry = {"lines": lines, "eval": top}
                if lines:
                    first = infos[0]["pv"][0]
                    self.cache[key] = {**top, "best": first.uci(), "bestSan": board.san(first)}
            self.lines_cache[key] = entry
        await self.direct(cid, {"t": "lines", "fen": fen, **entry})

    async def on_analyse_game(self, cid, msg):
        fens = msg.get("fens")
        gid = msg.get("gid")
        if not isinstance(fens, list) or not 0 < len(fens) <= 800:
            return
        boards = [self.parse_board(fen) for fen in fens]
        if any(board is None for board in boards):
            return
        total = len(boards)
        for i, board in enumerate(boards):
            if not self.online(cid):
                return
            result = await self.evaluate(board, GAME_LIMIT)
            await self.direct(
                cid, {"t": "analysis_progress", "gid": gid, "i": i, "total": total, **result}
            )
        await self.direct(cid, {"t": "analysis_done", "gid": gid})

    async def on_takeback(self, cid):
        g = self.game
        role = self.role(cid)
        if not g or g.result or role == "none":
            return
        if g.takeback_offer is None:
            if g.takeback_plies(role):
                g.takeback_offer = role
        elif g.takeback_offer != role:
            plies = g.takeback_plies(g.takeback_offer)
            if plies:
                g.undo(plies)
            else:
                g.takeback_offer = None

    async def on_takeback_decline(self, cid):
        g = self.game
        role = self.role(cid)
        if not g or g.result or role == "none" or g.takeback_offer is None:
            return
        offerer = g.takeback_offer
        g.takeback_offer = None
        if offerer != role:
            target = g.white if offerer == "white" else g.black
            await self.direct(target, {"t": "takeback_declined"})

    async def engine_job(self, cid, handler, msg):
        try:
            await handler(cid, msg)
        except FileNotFoundError:
            log.error("stockfish not found: install it or set STOCKFISH=/path/to/stockfish")
            await self.direct(
                cid,
                {
                    "t": "eval_error",
                    "message": "Stockfish not found. Install it with: sudo pacman -S stockfish",
                },
            )
        except Exception as error:
            log.exception("stockfish analysis failed")
            await self.direct(cid, {"t": "eval_error", "message": f"Stockfish failed: {error}"})

    async def handle(self, cid, msg):
        kind = msg.get("t")
        jobs = {
            "eval": self.on_eval,
            "lines": self.on_lines,
            "analyse_game": self.on_analyse_game,
        }
        if kind in jobs:
            task = asyncio.create_task(self.engine_job(cid, jobs[kind], msg))
            self.tasks.add(task)
            task.add_done_callback(self.tasks.discard)
            return
        handlers = {
            "start": lambda: self.on_start(cid, msg),
            "accept": lambda: self.on_accept(cid),
            "decline": lambda: self.on_decline(cid),
            "cancel": lambda: self.on_cancel(cid),
            "move": lambda: self.on_move(cid, msg),
            "resign": lambda: self.on_resign(cid),
            "draw": lambda: self.on_draw(cid),
            "draw_decline": lambda: self.on_draw_decline(cid),
            "takeback": lambda: self.on_takeback(cid),
            "takeback_decline": lambda: self.on_takeback_decline(cid),
        }
        handler = handlers.get(kind)
        if handler:
            await handler()
            await self.push()


hub = Hub()
setup = {"done": False, "mode": None}


async def index(request):
    return web.FileResponse(BASE / "static" / "index.html")


async def static_file(request):
    root = (BASE / "static").resolve()
    target = (root / request.match_info["path"]).resolve()
    if root not in target.parents or not target.is_file():
        raise web.HTTPNotFound()
    content_type = CONTENT_TYPES.get(target.suffix.lower(), "application/octet-stream")
    return web.Response(
        body=target.read_bytes(),
        content_type=content_type,
        headers={"Cache-Control": "no-cache"},
    )


async def status(request):
    return web.json_response(
        {
            "configured": setup["done"],
            "mode": setup["mode"],
            "ssid": SSID,
            "addr": f"{ADDR}:{PORT}",
            "local": request.remote in LOCAL,
        }
    )


async def do_setup(request):
    if setup["done"] or request.remote not in LOCAL:
        return web.json_response({"ok": False, "error": "forbidden"}, status=403)
    data = await request.json()
    mode = data.get("mode", "tether")

    if mode == "local":
        addresses = await asyncio.to_thread(lan_addresses)
        setup["done"] = True
        setup["mode"] = "local"
        return web.json_response(
            {"ok": True, "mode": "local", "urls": [f"http://{ip}:{PORT}" for ip in addresses]}
        )

    if mode != "tether":
        return web.json_response({"ok": False, "error": "Unknown mode"}, status=400)

    password = data.get("password", "")
    if not 8 <= len(password) <= 63:
        return web.json_response(
            {"ok": False, "error": "Password must be 8-63 characters"}, status=400
        )
    try:
        await asyncio.to_thread(start_hotspot, password)
    except FileNotFoundError:
        return web.json_response(
            {"ok": False, "error": "nmcli not found. Install and start NetworkManager"},
            status=500,
        )
    except subprocess.CalledProcessError as error:
        message = (error.stderr or b"").decode(errors="replace").strip() or str(error)
        return web.json_response({"ok": False, "error": message}, status=500)
    except Exception as error:
        return web.json_response({"ok": False, "error": str(error)}, status=500)
    setup["done"] = True
    setup["mode"] = "tether"
    return web.json_response(
        {"ok": True, "mode": "tether", "ssid": SSID, "urls": [f"http://{ADDR}:{PORT}"]}
    )


async def ws_handler(request):
    cid = request.query.get("id", "")
    if not cid or len(cid) > 64:
        raise web.HTTPBadRequest()
    ws = web.WebSocketResponse(heartbeat=20)
    await ws.prepare(request)
    if cid not in hub.players and len(hub.players) < 2:
        hub.players.append(cid)
    hub.cancel_leave(cid)
    hub.clients.setdefault(cid, set()).add(ws)
    await hub.push()
    async for raw in ws:
        if raw.type != WSMsgType.TEXT:
            continue
        try:
            msg = json.loads(raw.data)
        except json.JSONDecodeError:
            continue
        if isinstance(msg, dict):
            await hub.handle(cid, msg)
    sockets = hub.clients.get(cid)
    if sockets is not None:
        sockets.discard(ws)
        if not sockets:
            hub.on_gone(cid)
    await hub.push()
    return ws


async def on_cleanup(app):
    for task in list(hub.tasks) + list(hub.leaving.values()):
        task.cancel()
    if hub.engine:
        await hub.engine.quit()
    if setup["mode"] == "tether":
        await asyncio.to_thread(stop_hotspot)


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    if find_stockfish() is None:
        log.warning("stockfish not found: eval bar will not work")
    app = web.Application()
    app.router.add_get("/", index)
    app.router.add_get("/api/status", status)
    app.router.add_post("/api/setup", do_setup)
    app.router.add_get("/ws", ws_handler)
    app.router.add_get("/static/{path:.*}", static_file)
    app.on_cleanup.append(on_cleanup)
    web.run_app(app, host="0.0.0.0", port=PORT)


if __name__ == "__main__":
    main()
