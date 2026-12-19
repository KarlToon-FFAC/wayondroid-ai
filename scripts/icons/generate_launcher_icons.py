#!/usr/bin/env python3
"""AgentOS.apk launcher icon: minimalist flat black-and-white cartoon mini-bot mascot.

Shapes are defined once in a 108x108 coordinate space and emitted both as a
flat Android VectorDrawable (pure <path>, no gradients) and as SVG for the
preview renders (cairosvg).
"""
import io, math, os, sys, argparse
from PIL import Image, ImageDraw, ImageFilter, ImageFont
import numpy as np

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
AGENT_RES = os.path.join(REPO, "scripts", "agentos", "ui", "res")

BLACK = "#FF0D0D0F"
RIM = "#FF2C2C32"
WHITE = "#FFFFFFFF"

def f(v):
    return ("%.2f" % v).rstrip("0").rstrip(".")

def rr(x0, y0, x1, y1, r):
    return (f"M{f(x0+r)},{f(y0)} H{f(x1-r)} A{f(r)},{f(r)} 0 0 1 {f(x1)},{f(y0+r)} "
            f"V{f(y1-r)} A{f(r)},{f(r)} 0 0 1 {f(x1-r)},{f(y1)} H{f(x0+r)} "
            f"A{f(r)},{f(r)} 0 0 1 {f(x0)},{f(y1-r)} V{f(y0+r)} A{f(r)},{f(r)} 0 0 1 {f(x0+r)},{f(y0)} Z")

def squircle_head(cx, cy, hw, hh, n=2.6, steps=120, rot=0.0):
    """superellipse |x/hw|^n + |y/hh|^n = 1, optionally rotated (deg), as polygon path"""
    pts = []
    t0 = math.radians(rot)
    for i in range(steps):
        t = 2 * math.pi * i / steps
        c, s = math.cos(t), math.sin(t)
        x = hw * math.copysign(abs(c) ** (2 / n), c)
        y = hh * math.copysign(abs(s) ** (2 / n), s)
        xr = x * math.cos(t0) - y * math.sin(t0)
        yr = x * math.sin(t0) + y * math.cos(t0)
        pts.append((cx + xr, cy + yr))
    return "M" + " L".join(f"{f(x)},{f(y)}" for x, y in pts) + " Z"

def capsule(cx, cy, w, h, rot=0.0):
    """vertical rounded pill (w x h) rotated by rot degrees around its centre"""
    r = w / 2
    # build upright then rotate
    pts_top = []
    path = (f"M{f(cx-r)},{f(cy-h/2+r)} A{f(r)},{f(r)} 0 0 1 {f(cx+r)},{f(cy-h/2+r)} "
            f"L{f(cx+r)},{f(cy+h/2-r)} A{f(r)},{f(r)} 0 0 1 {f(cx-r)},{f(cy+h/2-r)} Z")
    if rot:
        path = rotate_path(path, rot, cx, cy)
    return path

def rotate_path(d, deg, cx, cy):
    """rotate absolute M/L/A path commands around (cx, cy) - handles our simple outputs"""
    import re
    t = math.radians(deg)
    def rp(x, y):
        dx, dy = x - cx, y - cy
        return cx + dx*math.cos(t) - dy*math.sin(t), cy + dx*math.sin(t) + dy*math.cos(t)
    tokens = re.findall(r"[MLAZ]|-?\d*\.?\d+", d)
    out, i = [], 0
    while i < len(tokens):
        tk = tokens[i]
        if tk == "M" or tk == "L":
            x, y = float(tokens[i+1]), float(tokens[i+2]); x, y = rp(x, y)
            out += [tk, f(x), f(y)]; i += 3
        elif tk == "A":
            rx, ry, xa, la, sw = tokens[i+1:i+6]
            x, y = float(tokens[i+6]), float(tokens[i+7]); x, y = rp(x, y)
            out += ["A", rx, ry, f(float(xa) + deg), la, sw, f(x), f(y)]; i += 8
        elif tk == "Z":
            out.append("Z"); i += 1
        else:
            raise ValueError(tk)
    res = ""
    for o in out:
        res += o if o in "MLAZ" else (("," if res and res[-1] not in "MLAZ" else "") + o)
    return res

def circle(cx, cy, r):
    return f"M{f(cx-r)},{f(cy)} a{f(r)},{f(r)} 0 1 0 {f(2*r)},0 a{f(r)},{f(r)} 0 1 0 {f(-2*r)},0 Z"

# ---------------------------------------------------------------- mascot params
P = dict(
    head=dict(cx=54, cy=60.5, hw=31.5, hh=27.0, n=2.7),
    ear_w=7.4, ear_h=18.0, ear_dx=33.0, ear_dy=2.0,
    ant_top=(61.0, 17.5), ant_base=(55.5, 36.0), ant_w=4.8, bobble_r=5.6,
    visor=dict(cx=54, cy=61.5, hw=23.0, hh=15.5, n=2.6),
    eyes=[dict(cx=46.0, cy=61.0, w=7.6, h=14.0, rot=0), dict(cx=62.0, cy=61.0, w=7.6, h=14.0, rot=0)],
)

def mascot_nodes(p=P):
    """returns list of (pathData, fill) in paint order"""
    h = p["head"]
    nodes = []
    # antenna stem (behind head) - tilted playful
    (tx, ty), (bx, by) = p["ant_top"], p["ant_base"]
    ang = math.degrees(math.atan2(tx - bx, by - ty))
    mx, my = (tx + bx) / 2, (ty + by) / 2
    length = math.hypot(tx - bx, ty - by) + p["ant_w"]
    nodes.append((capsule(mx, my, p["ant_w"], length, ang), WHITE))
    nodes.append((circle(tx, ty, p["bobble_r"]), WHITE))
    # ear pods
    for s in (-1, 1):
        nodes.append((capsule(h["cx"] + s * p["ear_dx"], h["cy"] + p["ear_dy"], p["ear_w"], p["ear_h"]), WHITE))
    # head
    nodes.append((squircle_head(h["cx"], h["cy"], h["hw"], h["hh"], h["n"]), WHITE))
    # visor
    v = p["visor"]
    nodes.append((squircle_head(v["cx"], v["cy"], v["hw"], v["hh"], v["n"]), BLACK))
    # eyes
    for e in p["eyes"]:
        nodes.append((capsule(e["cx"], e["cy"], e["w"], e["h"], e.get("rot", 0)), WHITE))
    return nodes

def tile_nodes():
    tile = rr(2, 2, 106, 106, 24)
    rim = rr(2.9, 2.9, 105.1, 105.1, 23.1)
    return tile, rim

def to_svg_color(c):
    return "#" + c[-6:]

def render_icon(size, p=P):
    import cairosvg
    tile, rim = tile_nodes()
    parts = [f'<defs><clipPath id="t"><path d="{tile}"/></clipPath></defs>',
             f'<g clip-path="url(#t)"><path d="M0,0 H108 V108 H0 Z" fill="{to_svg_color(BLACK)}"/></g>',
             f'<path d="{rim}" fill="none" stroke="{to_svg_color(RIM)}" stroke-width="1.8"/>']
    for d, c in mascot_nodes(p):
        parts.append(f'<path d="{d}" fill="{to_svg_color(c)}"/>')
    svg = f'<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="0 0 108 108">' + "".join(parts) + "</svg>"
    return Image.open(io.BytesIO(cairosvg.svg2png(bytestring=svg.encode(), output_width=size, output_height=size))).convert("RGBA")

def vector_xml(p=P):
    tile, rim = tile_nodes()
    L = ['<?xml version="1.0" encoding="utf-8"?>',
         '<!-- Generated by scripts/icons/generate_launcher_icons.py - edit the generator, not this file. -->',
         '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
         '    android:width="48dp" android:height="48dp"',
         '    android:viewportWidth="108" android:viewportHeight="108">',
         '    <group>',
         f'        <clip-path android:pathData="{tile}" />',
         f'        <path android:pathData="M0,0 H108 V108 H0 Z" android:fillColor="{BLACK}" />',
         '    </group>',
         f'    <path android:pathData="{rim}" android:fillColor="#00000000" android:strokeColor="{RIM}" android:strokeWidth="1.8" />']
    for d, c in mascot_nodes(p):
        L.append(f'    <path android:pathData="{d}" android:fillColor="{c}" />')
    L.append('</vector>')
    return "\n".join(L) + "\n"



# ---------------------------------------------------------------- resources
def generate_resources():
    path = os.path.join(AGENT_RES, "drawable", "ic_agentos.xml")
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(vector_xml(P))
    print("wrote", os.path.relpath(path, REPO))

# ---------------------------------------------------------------- previous versions (for the preview only)
OLD_AGENT_SVG = ('<svg xmlns="http://www.w3.org/2000/svg" width="{s}" height="{s}" viewBox="0 0 48 48">'
    '<path fill="#173B34" d="M11,1 H37 Q47,1 47,11 V37 Q47,47 37,47 H11 Q1,47 1,37 V11 Q1,1 11,1 Z"/>'
    '<path fill="#D7EC97" d="M22,9 H26 V17 H22 Z M22,31 H26 V39 H22 Z M9,22 H17 V26 H9 Z M31,22 H39 V26 H31 Z M19,19 H29 V29 H19 Z"/></svg>')

def original_agent_icon(size):
    import cairosvg
    return Image.open(io.BytesIO(cairosvg.svg2png(bytestring=OLD_AGENT_SVG.format(s=size).encode()))).convert("RGBA")

def _glass_icon(size, src):
    """render an earlier layered-glass AgentOS icon from the saved generator of that revision"""
    import importlib.util
    spec = importlib.util.spec_from_file_location("prev_gen_" + os.path.basename(src).replace(".", "_"), src)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod.new_agent_icon(size)

# ---------------------------------------------------------------- preview sheet
FONT_R = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
FONT_B = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"

def font(size, bold=False):
    return ImageFont.truetype(FONT_B if bold else FONT_R, size)

def vgrad(w, h, top, bottom):
    t = np.array(Image.new("RGB", (1, 1), top), dtype=float)[0, 0]
    b = np.array(Image.new("RGB", (1, 1), bottom), dtype=float)[0, 0]
    ramp = np.linspace(0, 1, h)[:, None, None]
    arr = (t * (1 - ramp) + b * ramp).astype("uint8").repeat(w, axis=1)
    return Image.fromarray(arr).convert("RGBA")

def shadow_paste(sheet, icon, xy, blur=18, alpha=110, dy=10):
    a = icon.getchannel("A")
    sh = Image.new("RGBA", icon.size, (0, 0, 0, 0))
    sh.putalpha(a.point(lambda v: v * alpha // 255))
    pad = blur * 3
    canvas = Image.new("RGBA", (icon.size[0] + 2*pad, icon.size[1] + 2*pad), (0, 0, 0, 0))
    canvas.alpha_composite(sh, (pad, pad))
    canvas = canvas.filter(ImageFilter.GaussianBlur(blur))
    sheet.alpha_composite(canvas, (xy[0] - pad, xy[1] - pad + dy))
    sheet.alpha_composite(icon, xy)

def label(d, xy, text, size=30, fill=(40, 46, 60, 255), bold=False, anchor="mm"):
    d.text(xy, text, font=font(size, bold), fill=fill, anchor=anchor)

def rounded_panel(img, radius=32):
    m = Image.new("L", img.size, 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, img.size[0]-1, img.size[1]-1], radius=radius, fill=255)
    img.putalpha(m)
    return img

def build_preview(out, prev_teal=None, prev_bw=None):
    W, H = 2200, 2080
    sheet = vgrad(W, H, (245, 247, 251), (227, 232, 241))
    d = ImageDraw.Draw(sheet)
    ink = (24, 32, 52, 255); sub = (84, 96, 120, 255)
    M = 80
    line_col = (196, 204, 218, 255)
    new_icon = lambda sz: render_icon(sz, P)
    teal = (lambda sz: _glass_icon(sz, prev_teal)) if prev_teal else None
    bw = (lambda sz: _glass_icon(sz, prev_bw)) if prev_bw else None

    def heading(x, y, text):
        label(d, (x, y), text, 34, ink, True, "lm")

    def arrow(ax, yy):
        d.line([(ax, yy), (ax + 34, yy)], fill=(120, 132, 156, 255), width=5)
        d.polygon([(ax + 32, yy - 12), (ax + 52, yy), (ax + 32, yy + 12)], fill=(120, 132, 156, 255))

    label(d, (M, 80), "AgentOS  ·  Launcher Icon  ·  B&W Cartoon Mascot", 58, ink, True, "lm")
    label(d, (M, 140), "Guest AgentOS.apk (ai.agentos.console)   ·   Minimalist flat black-and-white mini-bot mascot   ·   pure-white character on near-black", 28, sub, False, "lm")
    d.line([(M, 186), (W - M, 186)], fill=line_col, width=2)

    # ---------- Band 1: hero + evolution ----------
    S = 420
    hx, hy = M + 40, 250
    shadow_paste(sheet, new_icon(S * 2).resize((S, S), Image.LANCZOS), (hx, hy), blur=26, alpha=110, dy=18)
    label(d, (hx + S//2, hy + S + 54), "New  ·  cartoon mascot", 32, ink, True)

    bx = 700
    heading(bx, hy + 10, "Evolution  →  new mascot")
    bs = 220
    by = hy + 80
    items = [(original_agent_icon(bs * 2), "Original · green")]
    if teal: items.append((teal(bs * 2), "Redesign · teal"))
    if bw: items.append((bw(bs * 2), "B&W glass"))
    items.append((new_icon(bs * 2), "New · mascot"))
    step = bs + 100
    for i, (ic, nm) in enumerate(items):
        x = bx + i * step
        shadow_paste(sheet, ic.resize((bs, bs), Image.LANCZOS), (x, by), blur=12, alpha=80)
        last = i == len(items) - 1
        label(d, (x + bs//2, by + bs + 40), nm, 25, ink if last else sub, last)
        if not last:
            arrow(x + bs + 24, by + bs//2)

    lines = ["A chubby pure-white mini-bot head with ear-pod headset nubs and a",
             "playfully tilted antenna with a round bobble. A dark rounded visor holds",
             "two bright pill eyes, so the face stays friendly and readable at 48px.",
             "Flat shapes only: near-black tile, subtle dark-gray hairline rim."]
    for i, line in enumerate(lines):
        label(d, (bx, by + bs + 100 + i * 38), line, 25, sub, False, "lm")

    d.line([(M, 820), (W - M, 820)], fill=line_col, width=2)

    # ---------- Band 2: light / dark backgrounds ----------
    b2 = 870
    heading(M, b2, "Light vs dark home-screen background")
    pw, ph = 980, 400
    for i, (top, bot, tc) in enumerate([((236, 242, 250), (206, 222, 240), (40, 50, 70, 255)),
                                        ((8, 8, 10), (0, 0, 0), (225, 230, 240, 255))]):
        wp = vgrad(pw, ph, top, bot); wd = ImageDraw.Draw(wp)
        trio = [(original_agent_icon(480), "Original")]
        if bw: trio.append((bw(480), "Previous · B&W glass"))
        trio.append((new_icon(480), "New · mascot"))
        n = len(trio)
        slot = pw / n
        for j, (ic, nm) in enumerate(trio):
            cx = slot * j + slot / 2
            wp.alpha_composite(ic.resize((210, 210), Image.LANCZOS), (int(cx - 105), 65))
            wd.text((cx, 322), nm, font=font(26), fill=tc, anchor="mm")
        sheet.alpha_composite(rounded_panel(wp), (M + i * (pw + 80), b2 + 44))

    d.line([(M, 1380), (W - M, 1380)], fill=line_col, width=2)

    # ---------- Band 3: small sizes ----------
    cy = 1420
    heading(M, cy, "Small launcher sizes at true pixel size  ·  48 / 72 / 96 / 144 / 192 px")
    panel_w, panel_h = W - 2 * M, 560
    half = panel_w // 2
    panel = Image.new("RGBA", (panel_w, panel_h), (0, 0, 0, 0))
    panel.alpha_composite(vgrad(half, panel_h, (236, 242, 250), (214, 226, 242)), (0, 0))
    panel.alpha_composite(vgrad(panel_w - half, panel_h, (16, 16, 18), (0, 0, 0)), (half, 0))
    pdr = ImageDraw.Draw(panel)
    big = new_icon(768)
    prev_big = bw(768) if bw else None
    sizes = (48, 72, 96, 144, 192)
    gap = 44
    total = sum(sizes) + gap * (len(sizes) - 1)
    row1_bottom, row2_bottom = 262, 520
    for off, tc, nm in [(0, (40, 50, 70, 255), "Light"), (half, (225, 230, 240, 255), "Dark")]:
        half_w = half if off == 0 else panel_w - half
        tag_w = 150
        area_x = off + tag_w + 20
        x = area_x + (off + half_w - 30 - area_x - total) / 2
        pdr.text((off + 30, (row1_bottom - 192 + row1_bottom) / 2), "Previous", font=font(24), fill=tc, anchor="lm")
        pdr.text((off + 30, row2_bottom - 96), "New", font=font(24), fill=tc, anchor="lm")
        pdr.text((off + 30, 34), nm, font=font(24, True), fill=tc, anchor="lm")
        for px in sizes:
            cx = x + px / 2
            if prev_big: panel.alpha_composite(prev_big.resize((px, px), Image.LANCZOS), (int(x), row1_bottom - px))
            panel.alpha_composite(big.resize((px, px), Image.LANCZOS), (int(x), row2_bottom - px))
            pdr.text((cx, row2_bottom + 24), f"{px}px", font=font(20), fill=tc, anchor="mm")
            x += px + gap
    sheet.alpha_composite(rounded_panel(panel, 30), (M, cy + 40))

    sheet.convert("RGB").save(out, optimize=True)
    print("preview", out)

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--preview", help="write a preview sheet PNG to this path")
    ap.add_argument("--prev-teal", help="saved generator of the teal redesign (preview only)")
    ap.add_argument("--prev-bw", help="saved generator of the B&W glass revision (preview only)")
    ap.add_argument("--no-resources", action="store_true")
    args = ap.parse_args()
    if not args.no_resources:
        generate_resources()
    if args.preview:
        build_preview(args.preview, args.prev_teal, args.prev_bw)
