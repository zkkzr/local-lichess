import { Chessground } from "/static/vendor/chessground.min.js";

const $ = (id) => document.getElementById(id);
const START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
const PIECE_DIR = "/static/vendor/pieces/";
const MONO_DIR = "/static/vendor/mono/";
const SOUND_NAMES = ["Move", "Capture", "Check", "Victory", "Defeat", "Draw", "GenericNotify"];

const sounds = {};
for (const name of SOUND_NAMES) {
  const audio = new Audio(`/static/vendor/sound/${name}.mp3`);
  audio.preload = "auto";
  sounds[name] = audio;
}

function play(name) {
  const audio = sounds[name];
  if (!audio) return;
  audio.currentTime = 0;
  audio.play().catch(() => {});
}

function makeId() {
  const bytes = crypto.getRandomValues(new Uint8Array(12));
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

const params = new URLSearchParams(location.search);
let cid = params.get("id") || localStorage.getItem("local-lichess-id");
if (!cid) {
  cid = makeId();
  localStorage.setItem("local-lichess-id", cid);
}

let S = null;
let ws = null;
let cg = null;
let idx = 0;
let follow = true;
let choice = "random";
let hiddenGid = null;
let dismissedGid = null;
let evalOn = false;
let lastGid = null;
let lastLen = 0;
let lastResult = null;
const evalCache = new Map();
let toastTimer = null;
let pre = [];
let preGid = null;
let premoveSentAt = -1;
let evalError = null;
let shownEval = null;
const linesCache = new Map();
let analysis = null;
let evalTimer = null;
const FILES = "abcdefgh";
const ROLE_ORDER = ["p", "n", "b", "r", "q"];
const CAPTURE_ORDER = ["q", "r", "b", "n", "p"];
const ROLE_VALUES = { p: 1, n: 3, b: 3, r: 5, q: 9 };
const START_COUNTS = { p: 8, n: 2, b: 2, r: 2, q: 1 };

function toast(text, ms = 2500) {
  const el = $("toast");
  el.textContent = text;
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.hidden = true; }, ms);
}

function send(payload) {
  if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(payload));
}

function connect() {
  const scheme = location.protocol === "https:" ? "wss" : "ws";
  ws = new WebSocket(`${scheme}://${location.host}/ws?id=${cid}`);
  ws.onmessage = (event) => {
    const msg = JSON.parse(event.data);
    if (msg.t === "state") onState(msg);
    else if (msg.t === "eval") onEval(msg);
    else if (msg.t === "eval_error") onEvalError(msg);
    else if (msg.t === "lines") onLines(msg);
    else if (msg.t === "analysis_progress") onAnalysisProgress(msg);
    else if (msg.t === "analysis_done") onAnalysisDone(msg);
    else if (msg.t === "takeback_declined") toast("Takeback declined");
    else if (msg.t === "declined") toast("Challenge declined");
    else if (msg.t === "draw_declined") toast("Draw offer declined");
  };
  ws.onclose = () => setTimeout(connect, 1000);
}

function visibleGame() {
  const g = S && S.game;
  return g && g.gid !== hiddenGid ? g : null;
}

function activeGame() {
  const g = S && S.game;
  return g && !g.result ? g : null;
}

function playMoveSound(san) {
  if (/[+#]/.test(san)) play("Check");
  else if (san.includes("x")) play("Capture");
  else play("Move");
}

function playResultSound(g) {
  if (g.result === "Draw") {
    play("Draw");
    return;
  }
  const winner = g.result.split(" ")[0].toLowerCase();
  if (S.role === "none") play("Draw");
  else play(winner === S.role ? "Victory" : "Defeat");
}

function onState(msg) {
  const prev = S;
  S = msg;
  const g = msg.game;

  if (msg.incoming && !(prev && prev.incoming)) play("GenericNotify");

  if (g) {
    if (g.gid !== lastGid) {
      lastGid = g.gid;
      lastLen = 0;
      lastResult = null;
      follow = true;
      evalOn = false;
      analysis = null;
      idx = 0;
    }
    const n = g.moves.length;
    const hidden = g.gid === hiddenGid;
    if (!hidden) {
      if (g.result && lastResult === null) playResultSound(g);
      else if (!g.result && n === lastLen + 1) playMoveSound(g.moves[n - 1]);
    }
    if (follow) idx = g.fens.length - 1;
    idx = Math.min(idx, g.fens.length - 1);
    if (n < lastLen) pre = [];
    lastLen = n;
    lastResult = g.result;
  }
  syncPremoves();
  render();
}

function onEval(msg) {
  evalError = null;
  evalCache.set(msg.fen, { cp: msg.cp, mate: msg.mate });
  renderEvalBar();
}

function onEvalError(msg) {
  const fresh = evalError !== msg.message;
  evalError = msg.message;
  if (fresh) toast(msg.message, 8000);
  if (analysis && !analysis.done) analysis = null;
  renderEvalBar();
  renderAnalysis();
}

function onLines(msg) {
  evalError = null;
  linesCache.set(msg.fen, msg.lines);
  if (msg.eval) evalCache.set(msg.fen, msg.eval);
  renderEvalBar();
  renderAnalysis();
  renderArrow();
}

function onAnalysisProgress(msg) {
  if (!analysis || analysis.gid !== msg.gid) return;
  analysis.evals[msg.i] = { cp: msg.cp, mate: msg.mate, best: msg.best, bestSan: msg.bestSan };
  analysis.count += 1;
  const fen = analysis.fens[msg.i];
  if (!evalCache.has(fen)) evalCache.set(fen, { cp: msg.cp, mate: msg.mate });
  renderAnalysis();
  renderEvalBar();
  renderArrow();
}

function onAnalysisDone(msg) {
  if (!analysis || analysis.gid !== msg.gid) return;
  analysis.done = true;
  render();
}

function requestEval() {
  clearTimeout(evalTimer);
  evalTimer = setTimeout(() => {
    const g = visibleGame();
    if (!evalOn || !g) return;
    const fen = g.fens[idx];
    if (!linesCache.has(fen)) send({ t: "lines", fen });
  }, 120);
}

function go(target) {
  const g = visibleGame();
  if (!g) return;
  const last = g.fens.length - 1;
  const before = idx;
  idx = Math.max(0, Math.min(last, target));
  follow = idx === last;
  render();
  requestEval();
  if (idx !== before) {
    if (idx > 0) playMoveSound(g.moves[idx - 1]);
    else play("Move");
  }
}

function parsePlacement(fen) {
  const map = new Map();
  fen.split(" ")[0].split("/").forEach((row, i) => {
    let x = 0;
    for (const ch of row) {
      if (ch >= "1" && ch <= "8") {
        x += Number(ch);
      } else {
        map.set(FILES[x] + (8 - i), {
          role: ch.toLowerCase(),
          color: ch === ch.toUpperCase() ? "white" : "black",
        });
        x += 1;
      }
    }
  });
  return map;
}

function toFen(map) {
  const rows = [];
  for (let rank = 8; rank >= 1; rank--) {
    let row = "";
    let empty = 0;
    for (const file of FILES) {
      const piece = map.get(file + rank);
      if (!piece) {
        empty += 1;
        continue;
      }
      if (empty) row += empty;
      empty = 0;
      row += piece.color === "white" ? piece.role.toUpperCase() : piece.role;
    }
    if (empty) row += empty;
    rows.push(row);
  }
  return `${rows.join("/")} w - - 0 1`;
}

function applyPremoves(base, color, moves) {
  const map = new Map(base);
  let valid = 0;
  for (const move of moves) {
    const piece = map.get(move.from);
    if (!piece || piece.color !== color) break;
    map.delete(move.from);
    const rank = move.from[1];
    const dx = FILES.indexOf(move.to[0]) - FILES.indexOf(move.from[0]);
    let placed = piece;
    if (piece.role === "p") {
      if (dx !== 0 && !map.has(move.to)) {
        const victimKey = move.to[0] + rank;
        const victim = map.get(victimKey);
        if (victim && victim.role === "p" && victim.color !== color) map.delete(victimKey);
      }
      if (move.to[1] === "8" || move.to[1] === "1") {
        placed = { role: move.promotion || "q", color };
      }
    }
    if (piece.role === "k" && Math.abs(dx) === 2) {
      const rookFrom = (dx > 0 ? "h" : "a") + rank;
      const rookTo = (dx > 0 ? "f" : "d") + rank;
      const rook = map.get(rookFrom);
      if (rook && rook.role === "r" && rook.color === color) {
        map.delete(rookFrom);
        map.set(rookTo, rook);
      }
    }
    map.set(move.to, placed);
    valid += 1;
  }
  return { map, valid };
}

function canReach(piece, x1, y1, x2, y2) {
  const dx = Math.abs(x1 - x2);
  const dy = Math.abs(y1 - y2);
  switch (piece.role) {
    case "n":
      return (dx === 1 && dy === 2) || (dx === 2 && dy === 1);
    case "b":
      return dx === dy;
    case "r":
      return dx === 0 || dy === 0;
    case "q":
      return dx === dy || dx === 0 || dy === 0;
    case "k":
      return (dx < 2 && dy < 2) || (dy === 0 && dx === 2 && x1 === 4 && y1 === (piece.color === "white" ? 0 : 7));
    case "p": {
      const step = piece.color === "white" ? 1 : -1;
      const startRank = piece.color === "white" ? 1 : 6;
      const forward = (y2 - y1) * step;
      if (dx > 1) return false;
      if (forward === 1) return true;
      return forward === 2 && dx === 0 && y1 === startRank;
    }
    default:
      return false;
  }
}

function premoveDests(map, color) {
  const dests = new Map();
  for (const [from, piece] of map) {
    if (piece.color !== color) continue;
    const x1 = FILES.indexOf(from[0]);
    const y1 = Number(from[1]) - 1;
    const list = [];
    for (let x2 = 0; x2 < 8; x2++) {
      for (let y2 = 0; y2 < 8; y2++) {
        if (x1 === x2 && y1 === y2) continue;
        const to = FILES[x2] + (y2 + 1);
        const target = map.get(to);
        if (target && target.color === color) continue;
        if (canReach(piece, x1, y1, x2, y2)) list.push(to);
      }
    }
    if (list.length) dests.set(from, list);
  }
  return dests;
}

function syncPremoves() {
  const g = S.game;
  if (!g || g.result || S.role === "none" || g.gid !== preGid) {
    pre = [];
    premoveSentAt = -1;
    preGid = g ? g.gid : null;
    return;
  }
  if (g.turn === S.role && pre.length && g.moves.length !== premoveSentAt) {
    const first = pre.shift();
    const options = g.dests[first.from];
    if (options && options.includes(first.to)) {
      premoveSentAt = g.moves.length;
      send({ t: "move", from: first.from, to: first.to, promotion: first.promotion });
    } else {
      pre = [];
    }
  }
}

function cancelPremoves() {
  if (!pre.length) return;
  pre = [];
  render();
}

function renderBoard() {
  const g = visibleGame();
  const orientation = S.role === "black" ? "black" : "white";
  let fen = START_FEN;
  let turn = "white";
  let lastMove;
  let checkColor = false;
  let mover;
  let dests = new Map();
  let premode = false;
  const marks = new Map();

  if (g) {
    const live = idx === g.fens.length - 1;
    fen = g.fens[idx];
    turn = idx % 2 === 0 ? "white" : "black";
    lastMove = idx > 0 ? g.lasts[idx - 1] : undefined;
    if (idx > 0 && /[+#]$/.test(g.moves[idx - 1])) checkColor = turn;
    if (live && !g.result && S.role !== "none") {
      if (g.turn === S.role) {
        mover = S.role;
        dests = new Map(Object.entries(g.dests));
      } else {
        const { map, valid } = applyPremoves(parsePlacement(fen), S.role, pre);
        pre = pre.slice(0, valid);
        if (pre.length) {
          fen = toFen(map);
          checkColor = false;
        }
        dests = premoveDests(map, S.role);
        mover = S.role;
        turn = S.role;
        premode = true;
        for (const move of pre) {
          marks.set(move.from, "premove-sq");
          marks.set(move.to, "premove-sq");
        }
      }
    }
  }

  $("board").classList.toggle("premode", premode);
  cg.set({
    fen,
    orientation,
    turnColor: turn,
    check: checkColor,
    lastMove,
    movable: { free: false, color: mover, dests, showDests: true },
    highlight: { custom: marks },
  });
  renderArrow();
}

function commitMove(from, to, promotion) {
  const g = visibleGame();
  const myTurn = g && !g.result && g.turn === S.role && idx === g.fens.length - 1;
  if (myTurn) {
    send({ t: "move", from, to, promotion });
    return;
  }
  pre.push({ from, to, promotion });
  render();
}

function onUserMove(from, to) {
  const piece = cg.state.pieces.get(to);
  const rank = to[1];
  if (piece && piece.role === "pawn" && (rank === "8" || rank === "1")) {
    askPromotion(from, to, S.role);
    return;
  }
  commitMove(from, to);
}

function askPromotion(from, to, color) {
  const box = $("promo-choices");
  box.innerHTML = "";
  for (const [letter, name] of [["q", "Q"], ["n", "N"], ["r", "R"], ["b", "B"]]) {
    const button = document.createElement("button");
    button.className = "promo-piece";
    const img = document.createElement("img");
    img.src = `${PIECE_DIR}${color[0]}${name}.svg`;
    img.alt = name;
    button.append(img);
    button.onclick = () => {
      $("promo").hidden = true;
      commitMove(from, to, letter);
    };
    box.append(button);
  }
  $("promo").hidden = false;
}

function renderMoves() {
  const el = $("moves");
  el.innerHTML = "";
  const g = visibleGame();
  if (!g) return;
  for (let i = 0; i < g.moves.length; i += 2) {
    const row = document.createElement("div");
    row.className = "row";
    const num = document.createElement("span");
    num.className = "num";
    num.textContent = String(i / 2 + 1);
    row.append(num);
    for (let j = i; j < i + 2; j++) {
      const cell = document.createElement("button");
      cell.className = "mv";
      if (j < g.moves.length) {
        cell.textContent = g.moves[j];
        cell.dataset.idx = String(j + 1);
        if (idx === j + 1) cell.classList.add("active");
      } else {
        cell.disabled = true;
      }
      row.append(cell);
    }
    el.append(row);
  }
  const active = el.querySelector(".active");
  if (active) active.scrollIntoView({ block: "nearest" });
  else if (follow) el.scrollTop = el.scrollHeight;
}

function statusText() {
  const g = visibleGame();
  if (!S.isPlayer) return g ? "Spectating" : "You are spectating";
  if (!g) {
    if (S.pending) return "Waiting for opponent to accept";
    return S.opponentOnline ? "Press Start to play" : "Waiting for opponent to join";
  }
  if (g.result) return g.result === "Draw" ? `Draw by ${g.reason}` : `${g.result} by ${g.reason}`;
  if (S.role === "none") return `${g.turn === "white" ? "White" : "Black"} to move`;
  if (g.turn === S.role) return "Your turn";
  return pre.length ? `Opponent's turn (${pre.length} premoves queued)` : "Opponent's turn";
}

function renderPanel() {
  const g = visibleGame();
  const live = activeGame();
  const last = g ? g.fens.length - 1 : 0;

  $("status").textContent = statusText();
  $("nav-first").disabled = !g || idx === 0;
  $("nav-prev").disabled = !g || idx === 0;
  $("nav-next").disabled = !g || idx === last;
  $("nav-last").disabled = !g || idx === last;

  const canAct = Boolean(live) && S.role !== "none";
  $("btn-draw").disabled = !canAct || live.drawOffer === S.role;
  $("btn-resign").disabled = !canAct;
  $("btn-clear-pre").hidden = pre.length === 0;

  const plies = live ? (live.turn !== S.role ? 1 : 2) : 0;
  $("btn-takeback").disabled = !canAct || live.moves.length < plies || Boolean(live.takebackOffer);
  const takebackBox = $("takebackbox");
  if (canAct && live.takebackOffer) {
    takebackBox.hidden = false;
    const mineTake = live.takebackOffer === S.role;
    $("takebacktext").textContent = mineTake ? "Takeback proposed" : "Opponent proposes a takeback";
    $("takeback-yes").hidden = mineTake;
    $("takeback-no").textContent = mineTake ? "Cancel" : "Decline";
  } else {
    takebackBox.hidden = true;
  }

  const box = $("drawbox");
  if (canAct && live.drawOffer) {
    box.hidden = false;
    const mine = live.drawOffer === S.role;
    $("drawtext").textContent = mine ? "Draw offer sent" : "Opponent offers a draw";
    $("draw-yes").hidden = mine;
    $("draw-no").textContent = mine ? "Cancel" : "Decline";
  } else {
    box.hidden = true;
  }

  const start = $("start");
  if (S.pending) {
    start.textContent = "Cancel";
    start.classList.remove("primary");
    start.disabled = false;
  } else {
    start.textContent = "Start";
    start.classList.add("primary");
    start.disabled = !(S.isPlayer && S.opponentOnline && !live);
  }

  for (const pick of document.querySelectorAll(".pick")) {
    pick.classList.toggle("selected", pick.dataset.color === choice);
    pick.disabled = Boolean(live) || S.pending;
  }
}

function renderModals() {
  $("challenge").hidden = !S.incoming;
  const g = visibleGame();
  const show = Boolean(g && g.result && g.gid !== dismissedGid);
  $("gameover").hidden = !show;
  if (show) {
    $("gameover-text").textContent = g.result === "Draw" ? `Draw by ${g.reason}` : `${g.result} by ${g.reason}`;
    $("gameover-new").hidden = !S.isPlayer;
  }
}

function describeEval(result, fen) {
  if (result.mate !== null && result.mate !== undefined) {
    if (result.mate === 0) {
      const white = fen.split(" ")[1] === "w" ? 0 : 100;
      return { white, label: white === 100 ? "1-0" : "0-1" };
    }
    return { white: result.mate > 0 ? 100 : 0, label: `M${Math.abs(result.mate)}` };
  }
  const white = 50 + 50 * (2 / (1 + Math.exp(-0.00368208 * result.cp)) - 1);
  return { white, label: (result.cp >= 0 ? "+" : "") + (result.cp / 100).toFixed(1) };
}

function renderArrow() {
  const g = visibleGame();
  let shapes = [];
  if (evalOn && g) {
    const fen = g.fens[idx];
    const lines = linesCache.get(fen);
    let best = lines && lines.length ? lines[0].uci : null;
    if (!best && analysis && analysis.gid === g.gid && analysis.evals[idx]) {
      best = analysis.evals[idx].best;
    }
    if (best) shapes = [{ orig: best.slice(0, 2), dest: best.slice(2, 4), brush: "green" }];
  }
  cg.setAutoShapes(shapes);
}

function textLine(text) {
  const row = document.createElement("div");
  row.className = "line-note";
  row.textContent = text;
  return row;
}

function renderGraph(g) {
  const el = $("graph");
  const ready = analysis && analysis.gid === g.gid && analysis.done;
  el.hidden = !ready;
  if (!ready) return;
  const n = g.fens.length;
  const W = 300;
  const H = 56;
  const points = [];
  for (let i = 0; i < n; i++) {
    const e = analysis.evals[i];
    const white = e ? describeEval(e, g.fens[i]).white : 50;
    const x = n === 1 ? 0 : (i / (n - 1)) * W;
    points.push(`${x.toFixed(1)},${(H - (white / 100) * H).toFixed(1)}`);
  }
  const cx = n === 1 ? 0 : (idx / (n - 1)) * W;
  el.innerHTML =
    `<svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="none">` +
    `<rect width="${W}" height="${H}" fill="#403d39"/>` +
    `<polygon points="0,${H} ${points.join(" ")} ${W},${H}" fill="#e8e8e8"/>` +
    `<line x1="0" y1="${H / 2}" x2="${W}" y2="${H / 2}" stroke="#888" stroke-width="0.5"/>` +
    `<line x1="${cx}" y1="0" x2="${cx}" y2="${H}" stroke="#629924" stroke-width="2"/>` +
    `</svg>`;
}

function renderAnalysis() {
  const box = $("analysis");
  const g = visibleGame();
  box.hidden = !(evalOn && g);
  if (box.hidden) return;
  const fen = g.fens[idx];

  const list = $("lines");
  list.innerHTML = "";
  const lines = linesCache.get(fen);
  if (!lines) {
    list.append(textLine(evalError ? "Engine unavailable" : "Analysing..."));
  } else if (!lines.length) {
    list.append(textLine("No moves in this position"));
  } else {
    for (const line of lines) {
      const info = describeEval(line, fen);
      const row = document.createElement("div");
      row.className = "line";
      const score = document.createElement("span");
      score.className = info.white >= 50 ? "line-eval pos" : "line-eval";
      score.textContent = line.mate !== null && line.mate !== undefined ? `#${line.mate}` : info.label;
      const moves = document.createElement("span");
      moves.className = "line-moves";
      moves.textContent = line.san;
      moves.title = line.san;
      row.append(score, moves);
      list.append(row);
    }
  }

  const mine = analysis && analysis.gid === g.gid;

  const button = $("analyse-start");
  if (mine && analysis.done) {
    button.hidden = true;
  } else {
    button.hidden = false;
    button.disabled = Boolean(mine);
    button.textContent = mine ? `Analysing ${analysis.count}/${analysis.total}` : "Computer analysis";
  }
  renderGraph(g);
}

function renderEvalBar() {
  const bar = $("evalbar");
  const g = visibleGame();
  bar.hidden = !(evalOn && g);
  if (bar.hidden) return;

  const flipped = S.role === "black";
  const fen = g.fens[idx];
  const result = evalCache.get(fen);
  let shown = { white: 50, label: evalError ? "n/a" : "" };
  if (result) {
    shown = describeEval(result, fen);
    shownEval = shown;
  } else if (shownEval) {
    shown = shownEval;
  }
  const { white, label } = shown;

  bar.classList.toggle("flip", flipped);
  $("evalfill").style.height = `${white}%`;
  const text = $("evallabel");
  text.textContent = label;
  const whiteSide = white >= 50;
  const atBottom = whiteSide !== flipped;
  text.style.top = atBottom ? "auto" : "0";
  text.style.bottom = atBottom ? "0" : "auto";
  text.style.color = whiteSide ? "#262421" : "#f1f1f1";
}

function materialInfo(fen) {
  const count = {
    white: { p: 0, n: 0, b: 0, r: 0, q: 0 },
    black: { p: 0, n: 0, b: 0, r: 0, q: 0 },
  };
  for (const piece of parsePlacement(fen).values()) {
    if (piece.role !== "k") count[piece.color][piece.role] += 1;
  }
  const missing = { white: {}, black: {} };
  const score = { white: 0, black: 0 };
  for (const color of ["white", "black"]) {
    let surplus = 0;
    for (const role of ["n", "b", "r", "q"]) {
      const diff = START_COUNTS[role] - count[color][role];
      missing[color][role] = Math.max(0, diff);
      surplus += Math.max(0, -diff);
    }
    missing[color].p = Math.max(0, START_COUNTS.p - count[color].p - surplus);
    for (const role of ROLE_ORDER) score[color] += ROLE_VALUES[role] * count[color][role];
  }
  return { missing, diff: score.white - score.black };
}

function fillStrip(el, side, info) {
  el.innerHTML = "";
  const other = side === "white" ? "black" : "white";
  for (const role of CAPTURE_ORDER) {
    const amount = info.missing[other][role];
    if (!amount) continue;
    const group = document.createElement("span");
    group.className = "cap-group";
    for (let i = 0; i < amount; i++) {
      const img = document.createElement("img");
      img.src = `${MONO_DIR}${role.toUpperCase()}.svg`;
      img.alt = "";
      group.append(img);
    }
    el.append(group);
  }
  const lead = side === "white" ? info.diff : -info.diff;
  if (lead > 0) {
    const tag = document.createElement("span");
    tag.className = "cap-diff";
    tag.textContent = `+${lead}`;
    el.append(tag);
  }
}

function renderCaptured() {
  const g = visibleGame();
  const info = materialInfo(g ? g.fens[idx] : START_FEN);
  const bottom = S.role === "black" ? "black" : "white";
  const top = bottom === "white" ? "black" : "white";
  fillStrip($("strip-bottom"), bottom, info);
  fillStrip($("strip-top"), top, info);
}

function render() {
  renderBoard();
  renderCaptured();
  renderMoves();
  renderPanel();
  renderModals();
  renderAnalysis();
  renderEvalBar();
}

function bindGame() {
  cg = Chessground($("board"), {
    fen: START_FEN,
    coordinates: true,
    animation: { duration: 150 },
    highlight: { lastMove: true, check: true },
    premovable: { enabled: false },
    draggable: { showGhost: true },
    movable: { free: false, showDests: true, events: { after: onUserMove } },
  });

  window.addEventListener("resize", () => cg.redrawAll());

  $("board").addEventListener(
    "mousedown",
    (event) => {
      if (event.button === 2 && pre.length) {
        event.preventDefault();
        event.stopPropagation();
        cancelPremoves();
      }
    },
    true
  );

  $("btn-clear-pre").onclick = cancelPremoves;

  $("analyse-start").onclick = () => {
    const g = visibleGame();
    if (!g || analysis) return;
    analysis = {
      gid: g.gid,
      fens: g.fens.slice(),
      evals: new Array(g.fens.length).fill(null),
      total: g.fens.length,
      count: 0,
      done: false,
    };
    send({ t: "analyse_game", gid: g.gid, fens: analysis.fens });
    renderAnalysis();
  };

  $("graph").addEventListener("click", (event) => {
    const g = visibleGame();
    if (!g) return;
    const rect = event.currentTarget.getBoundingClientRect();
    const ratio = (event.clientX - rect.left) / rect.width;
    go(Math.round(ratio * (g.fens.length - 1)));
  });

  window.addEventListener("keydown", (event) => {
    if (event.target.tagName === "INPUT") return;
    if (event.key === "Escape") {
      cancelPremoves();
      return;
    }
    const g = visibleGame();
    if (!g) return;
    if (event.key === "ArrowLeft") go(idx - 1);
    else if (event.key === "ArrowRight") go(idx + 1);
    else if (event.key === "ArrowUp" || event.key === "Home") go(0);
    else if (event.key === "ArrowDown" || event.key === "End") go(g.fens.length - 1);
  });

  $("nav-first").onclick = () => go(0);
  $("nav-prev").onclick = () => go(idx - 1);
  $("nav-next").onclick = () => go(idx + 1);
  $("nav-last").onclick = () => go(Number.MAX_SAFE_INTEGER);

  $("moves").addEventListener("click", (event) => {
    const target = event.target.closest(".mv");
    if (target && target.dataset.idx) go(Number(target.dataset.idx));
  });

  for (const pick of document.querySelectorAll(".pick")) {
    pick.onclick = () => {
      choice = pick.dataset.color;
      renderPanel();
    };
  }

  $("start").onclick = () => {
    if (S.pending) send({ t: "cancel" });
    else send({ t: "start", color: choice });
  };

  $("btn-draw").onclick = () => send({ t: "draw" });
  $("btn-takeback").onclick = () => send({ t: "takeback" });
  $("takeback-yes").onclick = () => send({ t: "takeback" });
  $("takeback-no").onclick = () => send({ t: "takeback_decline" });
  $("draw-yes").onclick = () => send({ t: "draw" });
  $("draw-no").onclick = () => send({ t: "draw_decline" });
  $("btn-resign").onclick = () => {
    if (confirm("Resign this game?")) send({ t: "resign" });
  };

  $("challenge-continue").onclick = () => send({ t: "accept" });
  $("challenge-cancel").onclick = () => send({ t: "decline" });

  $("gameover-new").onclick = () => {
    const g = visibleGame();
    if (!g) return;
    hiddenGid = g.gid;
    dismissedGid = g.gid;
    evalOn = false;
    analysis = null;
    idx = 0;
    send({ t: "start", color: choice });
    render();
  };

  $("gameover-close").onclick = () => {
    const g = visibleGame();
    if (!g) return;
    dismissedGid = g.gid;
    evalOn = true;
    shownEval = null;
    render();
    requestEval();
  };

  $("promo").addEventListener("click", (event) => {
    if (event.target.id === "promo") {
      $("promo").hidden = true;
      render();
    }
  });
}

function showScreen(name) {
  for (const id of ["setup", "setup-done", "wait", "game"]) $(id).hidden = id !== name;
}

function startGame() {
  showScreen("game");
  bindGame();
  connect();
}

async function getStatus() {
  const response = await fetch("/api/status");
  return response.json();
}

async function boot() {
  const status = await getStatus();
  if (status.configured) {
    startGame();
    return;
  }
  if (!status.local) {
    showScreen("wait");
    const timer = setInterval(async () => {
      const next = await getStatus();
      if (next.configured) {
        clearInterval(timer);
        startGame();
      }
    }, 2000);
    return;
  }
  showScreen("setup");

  const setupButtons = [$("setup-local"), $("setup-tether")];

  async function runSetup(mode) {
    const error = $("setup-error");
    error.hidden = true;
    const password = $("setup-password").value;
    if (mode === "tether" && (password.length < 8 || password.length > 63)) {
      error.textContent = "Password must be 8-63 characters";
      error.hidden = false;
      return;
    }
    for (const button of setupButtons) button.disabled = true;
    try {
      const response = await fetch("/api/setup", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ mode, password }),
      });
      const data = await response.json();
      if (data.ok) {
        showDone(data);
        return;
      }
      error.textContent = data.error;
    } catch (failure) {
      error.textContent = "Could not reach the server";
    }
    error.hidden = false;
    for (const button of setupButtons) button.disabled = false;
  }

  $("setup-form").onsubmit = (event) => {
    event.preventDefault();
    runSetup("tether");
  };
  $("setup-local").onclick = () => runSetup("local");
}

function showDone(data) {
  const list = $("done-urls");
  list.innerHTML = "";
  for (const url of data.urls) {
    const line = document.createElement("div");
    line.className = "address";
    line.textContent = url;
    list.append(line);
  }
  let text;
  if (data.mode === "tether") {
    text = `Join the Wi-Fi network ${data.ssid} on the other device and open`;
  } else if (data.urls.length) {
    text = "Connect the other device to the same Wi-Fi as this computer and open";
  } else {
    text = "Could not detect the address of this computer. Find it with the ip addr command and open it on port 3000.";
  }
  $("done-text").textContent = text;
  showScreen("setup-done");
  $("done-continue").onclick = startGame;
}

boot();
