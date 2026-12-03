"""Writes src/main/resources/text-widths.txt: how wide the vanilla default font draws each character, and each
block, item, entity and enchantment name in English and Russian, in half pixels.

A dialog centres every line of its text, so a page is lined up on the left by padding each line to one width,
and the server has neither the font nor the client's names to measure with. The table is read once from the
client jar and the assets of the game version the plugin is built for. Run it again when that version changes:
py -I scripts/text-widths.py 26.3   (needs Pillow)
"""
import io
import json
import pathlib
import sys
import tempfile
import urllib.request
import zipfile

from PIL import Image

MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
OBJECTS = "https://resources.download.minecraft.net"
OUT = pathlib.Path(__file__).resolve().parent.parent / "src/main/resources/text-widths.txt"
# The names a lookup line draws by their translation key (Ui.game, Verbs).
NAMES = ("block.minecraft.", "item.minecraft.", "entity.minecraft.", "enchantment.minecraft.")


def get(url):
    with urllib.request.urlopen(url) as response:
        return response.read()


def short(identifier):
    return identifier.removeprefix("minecraft:")


def main(version):
    manifest = json.loads(get(MANIFEST))
    meta = json.loads(get(next(v["url"] for v in manifest["versions"] if v["id"] == version)))
    index = json.loads(get(meta["assetIndex"]["url"]))["objects"]
    # The jar is somebody else's download: it is only read as a zip, in a directory of its own.
    with tempfile.TemporaryDirectory() as scratch:
        path = pathlib.Path(scratch) / "client.jar"
        path.write_bytes(get(meta["downloads"]["client"]["url"]))
        jar = zipfile.ZipFile(io.BytesIO(path.read_bytes()))
    names = set(jar.namelist())

    def asset(name):
        """A file of the vanilla resources: a downloaded asset first, for the jar's include/unifont.json is an
        empty stand-in for the downloaded one."""
        if f"minecraft/{name}" in index:
            digest = index[f"minecraft/{name}"]["hash"]
            return get(f"{OBJECTS}/{digest[:2]}/{digest}")
        return jar.read(f"assets/minecraft/{name}")

    widths = {}  # codepoint -> advance in half pixels; the first provider to have a character draws it

    def provide(codepoint, half):
        widths.setdefault(codepoint, half)

    def load(font):
        for p in json.loads(asset(f"font/{short(font)}.json"))["providers"]:
            # Fonts a player can switch off: Force Unicode skips the bitmaps, the Japanese variant is opt-in.
            if p.get("filter", {}).get("jp"):
                continue
            kind = short(p["type"])
            if kind == "reference":
                load(p["id"])
            elif kind == "space":
                for char, advance in p["advances"].items():
                    provide(ord(char), round(advance * 2))
            elif kind == "bitmap":
                bitmap(p)
            elif kind == "unihex":
                unihex(p)

    def bitmap(p):
        # BitmapProvider: the cell's rightmost column with any alpha, scaled to the glyph height, plus one.
        image = Image.open(io.BytesIO(asset("textures/" + short(p["file"])))).convert("RGBA")
        rows = p["chars"]
        cell_w, cell_h = image.width // len(rows[0]), image.height // len(rows)
        scale = p.get("height", 8) / cell_h
        alpha = image.getchannel("A").load()
        for y, row in enumerate(rows):
            for x, char in enumerate(row):
                if char in ("\0", " "):
                    continue
                used = next((i + 1 for i in range(cell_w - 1, -1, -1) if any(alpha[x * cell_w + i, y * cell_h + j] for j in range(cell_h))), 0)
                provide(ord(char), (int(0.5 + used * scale) + 1) * 2)

    def unihex(p):
        # UnihexProvider: (right - left + 1) / 2 + 1, the columns from the leftmost to the rightmost lit one
        # unless the provider fixes them for a range; a blank glyph spans its whole width.
        overrides = [(ord(o["from"]), ord(o["to"]), o["left"], o["right"]) for o in p.get("size_overrides", [])]
        hexes = zipfile.ZipFile(io.BytesIO(asset(short(p["hex_file"]))))
        for member in hexes.namelist():
            if not member.endswith(".hex"):
                continue
            for line in hexes.read(member).decode().splitlines():
                code, _, bits = line.partition(":")
                if not bits:
                    continue
                codepoint, bit_width = int(code, 16), len(bits) * 4 // 16
                fixed = next(((l, r) for a, b, l, r in overrides if a <= codepoint <= b), None)
                if fixed:
                    left, right = fixed
                else:
                    value = int(bits, 16)
                    mask = 0
                    for row in range(16):
                        mask |= (value >> ((15 - row) * bit_width)) & ((1 << bit_width) - 1)
                    if mask == 0:
                        left, right = 0, bit_width
                    else:
                        left = bit_width - mask.bit_length()
                        right = bit_width - 1 - ((mask & -mask).bit_length() - 1)
                provide(codepoint, ((right - left + 1) // 2 + 1) * 2)

    load("default")

    def measure(text):
        return sum(widths.get(ord(c), 12) for c in text)

    english = json.loads(jar.read("assets/minecraft/lang/en_us.json"))
    russian = json.loads(asset("lang/ru_ru.json"))
    out = [f"# half-pixel widths in the vanilla default font, from the {version} client; scripts/text-widths.py",
           "# c <first> <widths>: consecutive characters from the hex code point <first>, one width each as chr(48 + width)",
           "# n <key> <en> <ru>: names"]
    start, chunk = 0, []
    for codepoint in sorted(widths):
        if chunk and (codepoint != start + len(chunk) or len(chunk) == 128):
            out.append(f"c {start:x} {''.join(chunk)}")
            chunk = []
        if not chunk:
            start = codepoint
        chunk.append(chr(48 + widths[codepoint]))
    out.append(f"c {start:x} {''.join(chunk)}")
    for key in sorted(k for k in english if k.startswith(NAMES)):
        out.append(f"n {key} {measure(english[key])} {measure(russian.get(key, english[key]))}")
    OUT.write_text("\n".join(out) + "\n", encoding="utf-8")
    print(f"{len(widths)} characters, {len(out) - 2} lines -> {OUT}")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "26.3")
