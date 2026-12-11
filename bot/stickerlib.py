"""Everything the sticker wizard needs: read any Telegram/GIF/video/image asset, turn it into one
Lottie dict the app can play, then paint that Lottie in a theme's colors.

Why this module exists: the app plays Lottie, Telegram hands out TGS (gzipped Lottie), video stickers
(webm), GIFs and flat PNGs, and an admin who is asked to "upload a Lottie JSON" has none. So the bot
does the conversion. Formats are sniffed from the bytes, never from the file name, because Telegram
renames what it stores.

Video frames need a decoder. Pillow reads GIF/WebP/APNG by itself; webm/mp4 go through the static
ffmpeg that imageio-ffmpeg ships as a wheel, so no system package is required.
"""
import base64
import colorsys
import gzip
import io
import json
import os
import shutil
import subprocess
import tempfile
import zipfile

try:  # optional: only needed for mp4/webm stickers
    from PIL import Image, ImageDraw
    # Pillow 10 dropped the bare aliases the older code used; the server runs 13, dev boxes vary.
    LANCZOS = Image.Resampling.LANCZOS
    FASTOCTREE = Image.Quantize.FASTOCTREE
except AttributeError:  # pragma: no cover - ancient Pillow
    LANCZOS = Image.LANCZOS
    FASTOCTREE = Image.FASTOCTREE
except ImportError:  # pragma: no cover - the wizard says "install Pillow" instead of crashing
    Image = None
    ImageDraw = None
    LANCZOS = FASTOCTREE = None

# The app caches one small file per slot, so a raster sequence is kept modest on purpose:
# 20 frames at 192 px is ~250 KB of base64 PNG, which is what a sticker should cost.
MAX_FRAMES = 20
FRAME_SIDE = 192
NEUTRAL_SAT = 0.14  # below this a color is shading, not art: leave grays alone or faces break


class Unsupported(Exception):
    """Raised with a Persian sentence the admin can act on."""


# --------------------------------------------------------------------- sniff ----
def sniff(raw, name="", mime=""):
    """What did the admin actually send? Magic bytes first, name/mime only as a hint."""
    if not raw:
        raise Unsupported("فایل خالی است.")
    if len(raw) > 24 * 1024 * 1024:
        raise Unsupported("فایل بیشتر از ۲۴ مگابایت است؛ یک استیکر کوچک بفرستید.")
    head = raw[:16]
    if head[:2] == b"\x1f\x8b":
        return "tgs"
    if head[:4] in (b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08"):
        return "zip"
    if head[:4] == b"RIFF" and raw[8:12] == b"WEBP":
        return "webp"
    if head[:6] in (b"GIF87a", b"GIF89a"):
        return "gif"
    if head[:8] == b"\x89PNG\r\n\x1a\n":
        return "png"
    if head[:3] == b"\xff\xd8\xff":
        return "jpg"
    if head[:5] == b"<svge" or head[:4] == b"<svg" or head[:4] == b"\xef\xbb\xbf<":
        raise Unsupported("SVG مستقیم به Lottie تبدیل نمی‌شود؛ همان استیکر را در تلگرام بفرستید.")
    if head[4:12] in (b"ftypisom", b"ftypmp42", b"ftypM4V ", b"ftypmp4v") or head[:4] == b"ftyp":
        return "mp4"
    if head[:4] == b"\x1a\x45\xdf\xa3":
        return "webm"
    stripped = raw[:200].lstrip()
    if stripped[:1] in (b"{", b"["):
        return "json"
    low = (name or "").lower()
    if low.endswith((".tgs", ".json", ".lottie")):
        return "tgs"
    if low.endswith((".gif", ".webp", ".png", ".jpg", ".jpeg", ".mp4", ".webm", ".mov")):
        return low.rsplit(".", 1)[1].replace("jpeg", "jpg").replace("mov", "mp4")
    if (mime or "").startswith("video/"):
        return "mp4"
    raise Unsupported("فرمت ناشناخته (%s). یک استیکر تلگرام، گیف، یا فایل tgs/json بفرستید."
                      % (mime or head[:4].hex()))


# -------------------------------------------------------------------- lottie ----
def lottie_from_payload(raw):
    """TGS (gzipped Lottie), a zip holding the json, or a hand-made json file - all the same thing."""
    if raw[:2] == b"\x1f\x8b":
        raw = gzip.decompress(raw)
    elif raw[:4] in (b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08"):
        with zipfile.ZipFile(io.BytesIO(raw)) as zf:
            names = [n for n in zf.namelist() if n.lower().endswith(".json")]
            if not names:
                raise Unsupported("داخل zip هیچ json نبود.")
            raw = zf.read(names[0])
    text = raw.decode("utf-8", "replace").lstrip("\ufeff")
    try:
        lottie = json.loads(text)
    except ValueError:
        raise Unsupported("فایل JSON معتبر نبود؛ ممکن است نسخهٔ فشردهٔ lottie.zip باشد.")
    if not isinstance(lottie, dict) or not any(k in lottie for k in ("v", "layers", "w", "h")):
        raise Unsupported("این JSON انیمیشن Lottie نیست.")
    return lottie


def _ffmpeg():
    exe = os.environ.get("AYANDE_FFMPEG") or shutil.which("ffmpeg")
    if exe:
        return exe
    try:
        import imageio_ffmpeg
        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return None


def frames_from_video(raw, fps_target):
    """webm/mp4 -> list of RGBA frames, using a bundled ffmpeg and nothing else."""
    exe = _ffmpeg()
    if not exe:
        raise Unsupported("برای تبدیل ویدیو به استیکر، ffmpeg لازم است (pip install imageio-ffmpeg).")
    tmp = tempfile.mkdtemp(prefix="ayande_stk_")
    try:
        src = os.path.join(tmp, "in")
        with open(src, "wb") as f:
            f.write(raw)
        out = os.path.join(tmp, "f_%03d.png")
        cmd = [exe, "-y", "-i", src, "-vf",
               "fps=%d,scale=%d:-2" % (max(4, int(fps_target)), FRAME_SIDE * 2), out]
        err = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=180)
        paths = sorted(os.path.join(tmp, n) for n in os.listdir(tmp) if n.startswith("f_"))
        if not paths:
            raise Unsupported("ویدیو خوانده نشد: " + (err.stderr or b"")[-160:].decode("utf-8", "replace"))
        return [Image.open(p).convert("RGBA") for p in paths]
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def frames_from_payload(raw):
    """GIF / animated WebP / APNG / flat image -> list of RGBA frames plus the frame delay."""
    if Image is None:
        raise Unsupported("Pillow روی سرور نصب نیست (pip install pillow).")
    if sniff(raw) in ("mp4", "webm"):
        return frames_from_video(raw, 12), 12.0
    try:
        im = Image.open(io.BytesIO(raw))
    except Exception as e:
        raise Unsupported("تصویر باز نشد: %s" % str(e)[:120])
    fmt = (im.format or "").upper()
    if fmt in ("MP4", "WEBM", "MOV"):  # some containers reach Pillow as unknown
        return frames_from_video(raw, 12), 12.0
    frames, delays = [], []
    try:
        while True:
            frames.append(im.convert("RGBA"))
            delays.append(im.info.get("duration") or 100)
            im.seek(im.tell() + 1)
    except EOFError:
        pass
    if not frames:
        raise Unsupported("هیچ فریمی در فایل نبود.")
    fps = max(4.0, min(30.0, 1000.0 / max(20.0, sum(delays) / len(delays))))
    if fmt == "GIF":
        fps = max(4.0, min(24.0, fps))
    return frames, fps


def _fit(img, side):
    img = img.convert("RGBA")
    if max(img.size) > side:
        ratio = side / float(max(img.size))
        img = img.resize((max(1, int(img.width * ratio)), max(1, int(img.height * ratio))), LANCZOS)
    canvas = Image.new("RGBA", (side, side), (0, 0, 0, 0))
    canvas.paste(img, ((side - img.width) // 2, (side - img.height) // 2), img)
    return canvas


def _png_data_uri(img):
    small = img.quantize(colors=128, method=FASTOCTREE) if img.mode == "RGBA" else img
    buf = io.BytesIO()
    small.save(buf, format="PNG", optimize=True)
    return "data:image/png;base64," + base64.b64encode(buf.getvalue()).decode()


def _centered(pivot):
    return {"o": {"a": 0, "k": 100}, "r": {"a": 0, "k": 0},
            "p": {"a": 0, "k": [pivot[0], pivot[1], 0]}, "a": {"a": 0, "k": [pivot[0], pivot[1], 0]},
            "s": {"a": 0, "k": [100, 100, 100]}}


def lottie_from_frames(frames, fps, pulse=False):
    """Frame sequence -> Lottie: one image layer per frame, each alive for exactly one frame."""
    frames = list(frames)[:MAX_FRAMES]
    side = FRAME_SIDE
    fps = max(4, min(30, int(round(fps))))
    assets, layers = [], []
    for i, fr in enumerate(frames):
        assets.append({"id": "im%d" % i, "w": side, "h": side, "u": "",
                       "p": _png_data_uri(_fit(fr, side)), "e": 1})
        layers.append({"ddd": 0, "ind": i + 1, "ty": 2, "refId": "im%d" % i, "sr": 1,
                       "ks": _centered((side / 2.0, side / 2.0)), "ao": 0,
                       "ip": i, "op": i + 1, "st": 0, "bm": 0})
    op = max(2, len(frames))
    if pulse and len(layers) == 1:
        # a flat image would sit dead in the UI: give it one slow breath instead
        half, full = fps // 2 or 1, (fps) or 2
        layers[0]["op"] = full + 1
        layers[0]["ks"]["s"] = {"a": 1, "k": [
            {"i": {"x": [0.42, 0.42, 0.42], "y": [1, 1, 1]}, "o": {"x": [0.58, 0.58, 0.58], "y": [0, 0, 0]},
             "t": 0, "s": [100, 100, 100]},
            {"i": {"x": [0.42, 0.42, 0.42], "y": [1, 1, 1]}, "o": {"x": [0.58, 0.58, 0.58], "y": [0, 0, 0]},
             "t": half, "s": [106, 106, 100]},
            {"t": full, "s": [100, 100, 100]}]}
        op = full + 1
    return {"v": "5.7.4", "fr": fps, "ip": 0, "op": op, "w": side, "h": side,
            "nm": "ayande", "ddd": 0, "assets": assets, "layers": layers, "markers": []}


def convert(raw, name="", mime=""):
    """One pass over the bytes: (lottie, kind, frames, fps).

    frames is None for a vector sticker; for a GIF/video the caller gets the decoded frames back so the
    color versions and their preview come from the same decode instead of a second one.
    """
    kind = sniff(raw, name, mime)
    if kind in ("tgs", "zip", "json"):
        return lottie_from_payload(raw), "vector", None, 0.0
    frames, fps = frames_from_payload(raw)
    single = len(frames) == 1 and kind in ("png", "jpg")
    return lottie_from_frames(frames, fps, pulse=single), "frames", frames, fps


def to_lottie(raw, name="", mime=""):
    """Any accepted payload -> (lottie dict, kind) where kind is "vector" or "frames"."""
    kind = sniff(raw, name, mime)
    if kind in ("tgs", "zip", "json"):
        return lottie_from_payload(raw), "vector"
    frames, fps = frames_from_payload(raw)
    single = len(frames) == 1 and kind in ("png", "jpg")
    return lottie_from_frames(frames, fps, pulse=single), "frames"


def encode(lottie):
    return json.dumps(lottie, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


# ------------------------------------------------------------------ recolor ----
def _hex_rgb(h):
    h = (h or "").lstrip("#")
    if len(h) == 3:
        h = "".join(c * 2 for c in h)
    if len(h) != 6:
        h = "4dd6ff"
    return tuple(int(h[i:i + 2], 16) / 255.0 for i in (0, 2, 4))


def _hsv(rgb):
    return colorsys.rgb_to_hsv(*rgb)


def _rgb(hsv):
    h, s, v = hsv
    return tuple(max(0.0, min(1.0, c)) for c in colorsys.hsv_to_rgb(h % 1.0, max(0.0, min(1.0, s)), max(0.0, min(1.0, v))))


def _paint(src, hue, sat_boost=1.0, val_boost=1.0, sat_floor=None):
    """Re-hue one color, keeping its own brightness so shading and outlines survive."""
    r, g, b = src[:3]
    h, s, v = _hsv((r, g, b))
    if s < NEUTRAL_SAT:
        return [r, g, b]  # grays are shadows and highlights, not the artwork
    v = min(1.0, v * val_boost)
    s = s * sat_boost
    if sat_floor is not None:
        s = max(sat_floor, s)
    return list(_rgb((hue, s, v)))


def _recolor_vector(lottie, target, mode="single", second=None):
    """Returns a recolored copy. mode: single | bright | soft | two | orig."""
    out = json.loads(json.dumps(lottie))
    med = None
    if mode == "two" and second is not None:
        vals = []

        def collect(o):
            if isinstance(o, dict):
                if o.get("ty") in ("fl", "st") and isinstance(o.get("c"), dict):
                    k = o["c"].get("k")
                    if isinstance(k, list) and len(k) >= 3:
                        vals.append(sum(k[:3]) / 3.0)
                for v in o.values():
                    collect(v)
            elif isinstance(o, list):
                for v in o:
                    collect(v)
        collect(out)
        vals.sort()
        med = vals[len(vals) // 2] if vals else 0.5
    hue = _hsv(tuple(target))[0]
    hue2 = _hsv(tuple(second))[0] if second is not None else hue

    def visit(o):
        if isinstance(o, dict):
            for key in ("c", "sc"):
                node = o.get(key)
                if isinstance(node, dict) and isinstance(node.get("k"), list) and len(node["k"]) >= 3 \
                        and all(isinstance(x, (int, float)) for x in node["k"][:3]):
                    src = node["k"]
                    h, s, v = _hsv(tuple(src[:3]))
                    if s >= NEUTRAL_SAT:
                        pick = hue2 if (mode == "two" and med is not None and sum(src[:3]) / 3.0 > med) else hue
                        node["k"] = _paint(src, pick,
                                           sat_boost=0.55 if mode == "soft" else 1.0,
                                           val_boost=1.16 if mode == "bright" else 1.0) + list(src[3:4])
            grad = o.get("g")
            if isinstance(grad, dict) and isinstance(grad.get("k"), list):
                flat = grad["k"]
                if flat and all(isinstance(x, (int, float)) for x in flat):
                    for i in range(0, len(flat) - 2, 3):
                        h, s, v = _hsv(tuple(flat[i:i + 3]))
                        if s >= NEUTRAL_SAT:
                            new = _paint(flat[i:i + 3], hue, sat_boost=0.55 if mode == "soft" else 1.0,
                                         val_boost=1.16 if mode == "bright" else 1.0)
                            flat[i:i + 3] = new
            for v in o.values():
                visit(v)
        elif isinstance(o, list):
            for v in o:
                visit(v)
    visit(out)
    return out


def _tint_frames(frames, target, mode="single", second=None):
    """Same idea on pixels: rotate the hue, keep saturation structure, grays stay gray."""
    hue_img_target = int(round(_hsv(_hex_rgb(target))[0] * 255)) % 256
    hue2 = int(round(_hsv(_hex_rgb(second))[0] * 255)) % 256 if second else hue_img_target
    out = []
    for fr in frames[:MAX_FRAMES]:
        img = _fit(fr, FRAME_SIDE)
        hsv = img.convert("RGB").convert("HSV")
        h, s, v = hsv.split()
        if mode == "two":
            band = v.point(lambda p: 255 if p > 140 else 0)
            new_h = Image.composite(h.point(lambda p: hue2), h.point(lambda p: hue_img_target), band)
        else:
            new_h = h.point(lambda p: hue_img_target)
        new_s = s.point(lambda p: int(p * 0.55)) if mode == "soft" else (
            s.point(lambda p: min(255, int(p * 1.1))) if mode == "bright" else s)
        new_v = v.point(lambda p: min(255, int(p * 1.12))) if mode == "bright" else v
        rgb = Image.merge("HSV", (new_h, new_s, new_v)).convert("RGB").convert("RGBA")
        rgb.putalpha(img.split()[-1])
        out.append(rgb)
    return out


# ------------------------------------------------------------- the 5 versions ----
def variants(lottie, kind, frames=None, fps=12.0, accent="#4DD6FF", second=None, theme_label="تم"):
    """Five ready-to-save versions of one sticker, ordered exactly as the wizard shows them.

    The last one is always the untouched original: an admin who likes the artwork as Telegram drew it
    must be able to save that, too.
    """
    specs = [("main", "🎨 %s · تک‌رنگ" % theme_label, "single"),
             ("bright", "✨ %s · روشن" % theme_label, "bright"),
             ("two", "🌈 %s · دولایه" % theme_label, "two"),
             ("soft", "🌫 %s · نرم" % theme_label, "soft"),
             ("orig", "📦 همان رنگ اصلی", "orig")]
    out = []
    for key, label, mode in specs:
        if kind == "frames" and frames is not None:
            if mode == "orig":
                got = list(frames)
            else:
                got = _tint_frames(frames, accent, mode=mode, second=second or accent)
            out.append((key, label, lottie_from_frames(got, fps), got))
        else:
            if mode == "orig":
                copy = json.loads(json.dumps(lottie))
            else:
                copy = _recolor_vector(lottie, _hex_rgb(accent), mode=mode,
                                       second=_hex_rgb(second or accent))
            out.append((key, label, copy, None))
    return out


# ----------------------------------------------------------------- previews ----
def gif_from_frames(frames, fps=12.0, side=FRAME_SIDE):
    """Real animated preview for a frame-based sticker (Pillow writes the GIF itself)."""
    if Image is None or not frames:
        return None
    imgs = [_fit(f, side).convert("RGB") for f in frames[:MAX_FRAMES]]
    if len(imgs) == 1:
        imgs = [imgs[0], imgs[0]]
    buf = io.BytesIO()
    imgs[0].save(buf, format="GIF", save_all=True, append_images=imgs[1:],
                 duration=max(40, int(1000 / max(4.0, fps))), loop=0, disposal=2)
    return buf.getvalue()


def swatch_card(rows):
    """Color card for vector stickers: the palette of each version, so the choice is visible."""
    if Image is None:
        return None
    w, h, row = 460, 34 + 62 * len(rows), 62
    img = Image.new("RGB", (w, h), (12, 14, 22))
    d = ImageDraw.Draw(img)
    for i, (label, colors) in enumerate(rows):
        y = 22 + i * row
        for j, c in enumerate(colors[:5]):
            x = 18 + j * 74
            d.rounded_rectangle([x, y, x + 62, y + 44], radius=14,
                                fill=tuple(int(round(v * 255)) for v in c[:3]))
        d.text((18, y + 48), label[:46], fill=(222, 228, 240))
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def sample_colors(lottie, count=4):
    """A few dominant non-neutral fills, for the swatch card's 'before' column."""
    seen, out = set(), []
    def walk(o):
        if isinstance(o, dict):
            for key in ("c", "sc"):
                node = o.get(key)
                if isinstance(node, dict) and isinstance(node.get("k"), list) and len(node["k"]) >= 3:
                    rgb = tuple(round(v, 2) for v in node["k"][:3])
                    h, s, v = _hsv(rgb)
                    if s >= NEUTRAL_SAT and rgb not in seen:
                        seen.add(rgb)
                        out.append(list(rgb))
            for v in o.values():
                walk(v)
        elif isinstance(o, list):
            for v in o:
                walk(v)
    walk(lottie)
    return out[:count]


def sample_palette(accent, second=None, modes=("single", "bright", "soft"), n=5):
    a = _hex_rgb(accent)
    b = _hex_rgb(second or accent)
    cols = []
    for mode in modes:
        sat = 0.55 if mode == "soft" else 1.0
        val = 1.16 if mode == "bright" else 1.0
        cols.append(list(_rgb((_hsv(a)[0], a[1] * sat, min(1.0, a[2] * val)))))
    cols.append(list(_rgb((_hsv(b)[0], b[1], b[2]))))
    cols.append([0.93, 0.94, 0.96])
    return cols[:n]


def swatch_row(vkey, accent, second=None, lottie=None):
    """The colors one version actually paints with, for the preview card.

    Labels stay ASCII - Pillow's built-in font has no Persian glyphs, so the card shows indices and hex
    codes and the Persian caption rides on the Telegram message instead.
    """
    a, b = _hex_rgb(accent), _hex_rgb(second or accent)
    if vkey == "orig":
        return sample_colors(lottie or {}) or [list(a)]
    if vkey == "bright":
        return [list(_rgb((_hsv(a)[0], min(1.0, a[1] * 1.05), min(1.0, a[2] * 1.16)))),
                list(_rgb((_hsv(b)[0], min(1.0, b[1] * 1.05), min(1.0, b[2] * 1.16))))]
    if vkey == "soft":
        return [list(_rgb((_hsv(a)[0], a[1] * 0.55, a[2]))), list(_rgb((_hsv(b)[0], b[1] * 0.55, b[2])))]
    if vkey == "two":
        return [list(a), list(b)]
    return [list(a), list(b)]


def swatch_rows(versions, accent, second=None, lottie=None):
    """[(ascii label, colors)] - one preview row per version, hex codes so the card needs no font.

    Lives here rather than in the handler because it is pure: a wrong tuple shape fails in the selftest,
    not in front of the admin mid-wizard.
    """
    rows = []
    for i, version in enumerate(versions):
        vkey = version[0]
        cols = swatch_row(vkey, accent, second, lottie)
        hexes = " ".join("#%02X%02X%02X" % tuple(int(round(c * 255)) for c in col[:3]) for col in cols)
        rows.append(("%d) %s" % (i + 1, hexes), cols))
    return rows


def save_pending(slot, lottie_list, base_dir=None):
    """Variants live on disk between the upload and the admin's pick - never inside the FSM row."""
    d = os.path.join(base_dir or os.path.join(os.path.dirname(os.path.abspath(__file__)), "data",
                                              "stickers"), "pending")
    os.makedirs(d, exist_ok=True)
    paths = []
    for i, lottie in enumerate(lottie_list):
        p = os.path.join(d, "%s_%d.json" % (slot, i))
        with open(p, "wb") as f:
            f.write(encode(lottie))
        paths.append(p)
    return paths


def read_pending(paths):
    out = []
    for p in paths or []:
        try:
            with open(p, "rb") as f:
                out.append(f.read())
        except OSError:
            out.append(None)
    return out


def drop_pending(paths):
    for p in paths or []:
        try:
            os.remove(p)
        except OSError:
            pass
