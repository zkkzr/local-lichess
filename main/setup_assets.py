import io
import re
import sys
import tarfile
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).parent / "static" / "vendor"
CHESSGROUND_VERSION = "9.2.1"
CHESSGROUND_TARBALL = f"https://registry.npmjs.org/chessground/-/chessground-{CHESSGROUND_VERSION}.tgz"
LILA = "https://raw.githubusercontent.com/lichess-org/lila/master/public"
SOUNDS = ["Move", "Capture", "Check", "Victory", "Defeat", "Draw", "GenericNotify"]
PIECES = [color + piece for color in "wb" for piece in "KQRBNP"]
MONO_PIECES = "KQRBNP"
CHESSGROUND_FILES = {
    "package/dist/chessground.min.js": "chessground.min.js",
    "package/assets/chessground.base.css": "chessground.base.css",
    "package/assets/chessground.brown.css": "chessground.brown.css",
    "package/assets/chessground.cburnett.css": "chessground.cburnett.css",
}


def fetch(url):
    request = urllib.request.Request(url, headers={"User-Agent": "local-lichess-setup"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()


def fetch_resolving(url):
    data = fetch(url)
    for _ in range(5):
        text = data.strip()
        if len(text) < 200 and re.fullmatch(rb"[\w./-]+\.mp3", text):
            url = urllib.parse.urljoin(url, text.decode())
            data = fetch(url)
        else:
            break
    return data


def save(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def main():
    failed = []

    try:
        archive = tarfile.open(fileobj=io.BytesIO(fetch(CHESSGROUND_TARBALL)))
        for source, target in CHESSGROUND_FILES.items():
            save(ROOT / target, archive.extractfile(source).read())
        print(f"chessground {CHESSGROUND_VERSION} ok")
    except Exception as error:
        failed.append(f"chessground: {error}")

    for name in PIECES:
        try:
            save(ROOT / "pieces" / f"{name}.svg", fetch(f"{LILA}/piece/cburnett/{name}.svg"))
        except Exception as error:
            failed.append(f"piece {name}: {error}")

    for name in MONO_PIECES:
        try:
            data = fetch(f"{LILA}/piece/mono/{name}.svg").replace(b"#888", b"#fff")
            save(ROOT / "mono" / f"{name}.svg", data)
        except Exception as error:
            failed.append(f"mono piece {name}: {error}")

    for name in SOUNDS:
        try:
            save(ROOT / "sound" / f"{name}.mp3", fetch_resolving(f"{LILA}/sound/standard/{name}.mp3"))
        except Exception as error:
            failed.append(f"sound {name}: {error}")

    if failed:
        print("failed:")
        for line in failed:
            print(" ", line)
        sys.exit(1)
    print("all assets downloaded")


if __name__ == "__main__":
    main()
