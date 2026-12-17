#!/usr/bin/env python3
"""Cut the Gemini green-screen animation sheets in docs/eula into per-outfit clip frames.

    python3 tools/build_clips.py [--report]

Reads  docs/eula/eula_<folder>/*walk*|*wave*|*tsundere*  (4x2 grids on #00FF00)
Writes app/src/main/assets/character/clips/<outfit>/<clip>_<n>.webp
       app/src/main/assets/character/clips.json  (per-outfit clip description)

Every frame of a clip shares one canvas, aligned on the feet line, so playing the
frames in order does not jitter. All clips are scaled so the figure is OUT_H tall.
"""
import glob, json, os, sys
import cv2
import numpy as np
from PIL import Image, ImageFilter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "docs", "eula")
OUT = os.path.join(ROOT, "app", "src", "main", "assets", "character")
OUT_H = 560            # figure height of every exported frame
PAD = 6                # transparent margin around the figure (px at OUT_H scale)
COLS, ROWS = 4, 2

# docs/eula folder -> outfit id in pack.json
OUTFITS = {
    "main": "primary", "out": "casual", "home": "home", "winter": "winter",
    "date": "formal", "night": "sleepwear", "summer": "summer", "white": "special",
}
# patterns are tried in order; the first one that matches a file wins (walk2 = the 2nd, better walk sheet)
CLIPS = {"walk": ("*walk2*", "*walk*"), "wave": ("*wave*",), "tsundere": ("*tsundere*",)}
# "loop" = frames 0..n-1 then back to 0; "pingpong" = forward then backward
MODES = {"walk": "loop", "wave": "pingpong", "tsundere": "pingpong"}


def key_green(bgr):
    """Chroma-key #00FF00 and despill -> BGRA float arrays in 0..255."""
    b, g, r = [bgr[..., i].astype(np.float32) for i in range(3)]
    spill = g - np.maximum(r, b)
    a = np.clip((70.0 - spill) / 40.0, 0.0, 1.0)
    g2 = np.minimum(g, np.maximum(r, b) + 8.0)
    out = np.dstack([b, g2, r, a * 255.0])
    return out


def cells_of(path):
    img = cv2.imread(path, cv2.IMREAD_COLOR)
    h, w = img.shape[:2]
    cw, ch = w // COLS, h // ROWS
    k = key_green(img)
    res = []
    for ry in range(ROWS):
        for cx in range(COLS):
            res.append(k[ry * ch:(ry + 1) * ch, cx * cw:(cx + 1) * cw].copy())
    return res


def clean_alpha(f):
    """Keep only the largest blob (drops stray specks), light edge cleanup."""
    a = (f[..., 3] > 40).astype(np.uint8)
    n, lab, stats, _ = cv2.connectedComponentsWithStats(a, connectivity=8)
    if n <= 1:
        return f
    # keep every component that is at least 1% of the biggest (cape tips can detach)
    big = stats[1:, cv2.CC_STAT_AREA].max()
    keep = np.zeros_like(a)
    for i in range(1, n):
        if stats[i, cv2.CC_STAT_AREA] >= 0.01 * big:
            keep[lab == i] = 1
    f = f.copy()
    f[..., 3] *= keep
    return f


def bbox(f):
    ys, xs = np.where(f[..., 3] > 40)
    return xs.min(), ys.min(), xs.max() + 1, ys.max() + 1


def anchor_x(f, mode):
    ys, xs = np.where(f[..., 3] > 40)
    x0, y0, x1, y1 = bbox(f)
    if mode == "feet":      # standing poses: feet stay put, arms move
        sel = ys > y1 - 0.22 * (y1 - y0)
    else:                    # walking: whole body mass
        sel = np.ones_like(ys, dtype=bool)
    return float(xs[sel].mean())


def diff(a, b):
    """Mean abs BGRA difference inside the union silhouette (0 = identical)."""
    a = a[::2, ::2]
    b = b[::2, ::2]
    m = (np.maximum(a[..., 3], b[..., 3]) > 40).astype(np.float32)
    n = float(m.sum())
    if n == 0:
        return 0.0
    return float((np.abs(a - b).mean(axis=2) * m).sum() / n)


# frames closer than this to an earlier frame are dropped (the generator repeats
# half-cycles in row 2); waves/poses differ only slightly so they keep everything.
DEDUPE = {"walk": 0.0, "wave": 3.0, "tsundere": 3.0}


def build(report=False):
    meta = {}
    for folder, outfit in OUTFITS.items():
        for clip, pat in CLIPS.items():
            files = []
            for pt in pat:
                files = [p for p in glob.glob(os.path.join(SRC, "eula_" + folder, pt))
                         if p.lower().endswith((".jpeg", ".jpg"))]
                if files:
                    break
            if not files:
                print("missing", folder, clip)
                continue
            frames = [clean_alpha(f) for f in cells_of(sorted(files)[0])]
            if clip == "walk":
                frames = frames[:COLS]   # row 2 of the walk sheets just repeats row 1
            # drop near-duplicates (the generator often repeats the cycle in row 2)
            uniq = []
            for f in frames:
                if all(diff(f, u) > DEDUPE[clip] for u in uniq):
                    uniq.append(f)
            if report:
                print(f"{outfit:9s} {clip:9s} {len(frames)} cells -> {len(uniq)} unique")
                continue
            mode = "walk" if clip == "walk" else "feet"
            # ---- common canvas ----
            hs = [bbox(f)[3] - bbox(f)[1] for f in uniq]
            fig_h = max(hs)
            scale = OUT_H / fig_h
            ax = [anchor_x(f, mode) for f in uniq]
            left = max(a - bbox(f)[0] for a, f in zip(ax, uniq))
            right = max(bbox(f)[2] - a for a, f in zip(ax, uniq))
            cw = int(np.ceil((left + right) * scale)) + 2 * PAD
            ch = OUT_H + 2 * PAD
            outdir = os.path.join(OUT, "clips", outfit)
            os.makedirs(outdir, exist_ok=True)
            for old in glob.glob(os.path.join(outdir, clip + "_*.webp")):
                os.remove(old)
            names = []
            for i, (f, a) in enumerate(zip(uniq, ax)):
                x0, y0, x1, y1 = bbox(f)
                crop = f[y0:y1, x0:x1]
                # premultiply before resampling so the key colour never bleeds in
                al = crop[..., 3:4] / 255.0
                pm = np.dstack([crop[..., :3] * al, crop[..., 3:4]])
                nw, nh = int(round(crop.shape[1] * scale)), int(round(crop.shape[0] * scale))
                pm = cv2.resize(pm, (nw, nh), interpolation=cv2.INTER_LANCZOS4)
                alpha = np.clip(pm[..., 3:4], 0, 255)
                rgb = np.where(alpha > 1, pm[..., :3] / np.maximum(alpha / 255.0, 1e-3), 0)
                rgba = np.dstack([np.clip(rgb, 0, 255), alpha]).astype(np.uint8)
                canvas = np.zeros((ch, cw, 4), np.uint8)
                ox = int(round(PAD + left * scale - (a - x0) * scale))
                oy = PAD + OUT_H - nh          # feet line on the bottom of the figure box
                xs0, xs1 = max(ox, 0), min(ox + nw, cw)
                canvas[oy:oy + nh, xs0:xs1] = rgba[:, xs0 - ox:xs1 - ox]
                im = Image.fromarray(cv2.cvtColor(canvas, cv2.COLOR_BGRA2RGBA), "RGBA")
                rgb_im = im.convert("RGB").filter(ImageFilter.UnsharpMask(1.2, 60, 2))
                im = Image.merge("RGBA", (*rgb_im.split(), im.split()[3]))
                name = f"clips/{outfit}/{clip}_{i}.webp"
                im.save(os.path.join(OUT, name), "WEBP", quality=80, method=3)
                names.append(name)
            meta.setdefault(outfit, {})[clip] = {"frames": names, "w": cw, "h": ch,
                                                  "figure_h": OUT_H, "pad": PAD,
                                                  "mode": MODES[clip]}
            print(f"{outfit:9s} {clip:9s} {len(names)} frames  canvas {cw}x{ch}")
    if not report:
        with open(os.path.join(OUT, "clips.json"), "w", encoding="utf-8") as fh:
            json.dump(meta, fh, ensure_ascii=False, indent=1)


if __name__ == "__main__":
    build(report="--report" in sys.argv)
