#!/usr/bin/env bash
TAG="sf_17.1"
URL="https://github.com/official-stockfish/Stockfish/releases/download/${TAG}/stockfish-android-armv8.tar"
OUT="$(cd "$(dirname "$0")" && pwd)/app/src/main/jniLibs/arm64-v8a"
TMP="$(mktemp -d)"

mkdir -p "$OUT"
if curl -fsSL "$URL" -o "$TMP/stockfish.tar" && tar -xf "$TMP/stockfish.tar" -C "$TMP"; then
    BIN="$(find "$TMP" -type f -name 'stockfish-android-armv8' | head -n 1)"
    if [ -n "$BIN" ]; then
        cp "$BIN" "$OUT/libstockfish.so"
        chmod 755 "$OUT/libstockfish.so"
        echo "Stockfish ${TAG} bundled"
    else
        echo "Stockfish binary not found in the archive, building without the engine"
    fi
else
    echo "Stockfish download failed, building without the engine"
fi
rm -rf "$TMP"
exit 0
