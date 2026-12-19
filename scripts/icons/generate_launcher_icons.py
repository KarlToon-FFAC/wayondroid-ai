#!/usr/bin/env python3
"""AgentOS.apk (guest console) launcher icon generator.

Design: a layered geometric container / portal cradling a luminous AI voice
orb with resonance arcs and AI sparkles, on an obsidian-black gradient with an
ambient glow and lime-emerald accents.

The icon is defined once, in a 108x108 coordinate space, and emitted as the
AgentOS VectorDrawable `scripts/agentos/ui/res/drawable/ic_agentos.xml`
(referenced by the AgentOS manifest as android:icon). The host Wayondroid
APK icon is intentionally NOT touched by this script.

Usage:
  python3 -m venv .venv && .venv/bin/pip install pillow cairosvg numpy
  .venv/bin/python scripts/icons/generate_launcher_icons.py            # write ic_agentos.xml
  .venv/bin/python scripts/icons/generate_launcher_icons.py --preview /workspace/agentos-icon-preview.png \
        --old-icon <original ic_agentos.xml>
"""
import argparse, io, math, os, re, sys
from PIL import Image, ImageDraw, ImageFilter, ImageFont
import numpy as np

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
AGENT_RES = os.path.join(REPO, "scripts", "agentos", "ui", "res")

# ------------------------------------------------------------------ palettes
AGENT = dict(
    # Black-and-white glass palette: obsidian base, silver/white layered strokes, luminous white orb.
    bg_top="#FF2B2B30", bg_mid="#FF151517", bg_bottom="#FF070708",
    glow="#FFFFFFFF", glow2="#FFC9CDD4",
    frame_a="#FFFFFFFF", frame_b="#FFE3E5EA", frame_c="#FFAEB3BC",
    back_a="#FFE1E4E9", back_b="#FF9DA2AB",
    orb_a="#FFFFFFFF", orb_b="#FFF3F4F6", orb_c="#FFC3C7CE", orb_d="#FF6B7079",
    glass="#FF0B0B0D", spark="#FFFFFFFF", wave_end="#FFD5D8DE",
)

def A(h):
    """alpha 0..1 of an #AARRGGBB colour"""
    h = h.lstrip("#")
    return int(h[:2], 16) / 255 if len(h) == 8 else 1.0

def RGB(h):
    return "#" + h.lstrip("#")[-6:]

def alpha(h, a):
    return "#%02X%s" % (int(round(a * 255)), h.lstrip("#")[-6:])

def f(v):
    return ("%.2f" % v).rstrip("0").rstrip(".")

# ------------------------------------------------------------------ paths
def rr(x0, y0, x1, y1, r):
    return (f"M{f(x0+r)},{f(y0)} H{f(x1-r)} A{f(r)},{f(r)} 0 0 1 {f(x1)},{f(y0+r)} "
            f"V{f(y1-r)} A{f(r)},{f(r)} 0 0 1 {f(x1-r)},{f(y1)} H{f(x0+r)} "
            f"A{f(r)},{f(r)} 0 0 1 {f(x0)},{f(y1-r)} V{f(y0+r)} A{f(r)},{f(r)} 0 0 1 {f(x0+r)},{f(y0)} Z")

def circle(cx, cy, r):
    return (f"M{f(cx-r)},{f(cy)} a{f(r)},{f(r)} 0 1 0 {f(2*r)},0 a{f(r)},{f(r)} 0 1 0 {f(-2*r)},0 Z")

def sparkle(cx, cy, R, k=0.2):
    c = R * k
    return (f"M{f(cx)},{f(cy-R)} C{f(cx)},{f(cy-c)} {f(cx+c)},{f(cy)} {f(cx+R)},{f(cy)} "
            f"C{f(cx+c)},{f(cy)} {f(cx)},{f(cy+c)} {f(cx)},{f(cy+R)} "
            f"C{f(cx)},{f(cy+c)} {f(cx-c)},{f(cy)} {f(cx-R)},{f(cy)} "
            f"C{f(cx-c)},{f(cy)} {f(cx)},{f(cy-c)} {f(cx)},{f(cy-R)} Z")

def arc(cx, cy, r, a0, a1):
    x0, y0 = cx + r*math.cos(math.radians(a0)), cy + r*math.sin(math.radians(a0))
    x1, y1 = cx + r*math.cos(math.radians(a1)), cy + r*math.sin(math.radians(a1))
    large = 1 if (a1 - a0) % 360 > 180 else 0
    return f"M{f(x0)},{f(y0)} A{f(r)},{f(r)} 0 {large} 1 {f(x1)},{f(y1)}"

def rot_ellipse_path(cx, cy, rx, ry, deg):
    """ellipse rotated by deg, as a path (VectorDrawable has no ellipse primitive)"""
    t = math.radians(deg)
    ux, uy = math.cos(t), math.sin(t)
    x0, y0 = cx - rx*ux, cy - rx*uy
    x1, y1 = cx + rx*ux, cy + rx*uy
    return (f"M{f(x0)},{f(y0)} A{f(rx)},{f(ry)} {f(deg)} 1 0 {f(x1)},{f(y1)} "
            f"A{f(rx)},{f(ry)} {f(deg)} 1 0 {f(x0)},{f(y0)} Z")

FULL = "M0,0 H108 V108 H0 Z"

# ------------------------------------------------------------------ geometry
BACK = dict(box=(30.0, 27.5, 73.0, 70.5), r=12.5)
FRONT = dict(box=(35.0, 37.5, 78.0, 80.5), r=12.5, stroke=3.6)
ORB = dict(cx=56.5, cy=59.0, r=10.2)
WAVES = [dict(r=13.8, w=1.9, a0=-50, a1=50, alpha=0.95),
         dict(r=17.2, w=1.6, a0=-40, a1=40, alpha=0.65)]
LEFT_ARC = dict(a0=150, a1=210, alpha=0.9)
SPARK = dict(cx=67.8, cy=47.0, R=4.3)
SPARK2 = dict(cx=44.2, cy=46.2, R=2.3)
FG_SCALE = 0.955   # keeps all key shapes within r<=30 of (54,54), inside the 66dp safe circle
SHADOW = dict(cx=56.5, cy=62.0, r=28.0)

def inset(box, d):
    return (box[0]+d, box[1]+d, box[2]-d, box[3]-d)

# ------------------------------------------------------------------ scene graph
# node types: ("path", d, fill, opts) / ("stroke", d, color, width, opts) / ("group", children, scale)
# fill/color: "#AARRGGBB" or dict(kind="linear"/"radial", ..., stops=[(off, "#AARRGGBB"), ...])

def lin(x0, y0, x1, y1, stops):
    return dict(kind="linear", x0=x0, y0=y0, x1=x1, y1=y1, stops=stops)

def rad(cx, cy, r, stops):
    return dict(kind="radial", cx=cx, cy=cy, r=r, stops=stops)

def background_nodes(P):
    return [
        ("path", FULL, lin(0, 0, 108, 108, [(0, P["bg_top"]), (0.5, P["bg_mid"]), (1, P["bg_bottom"])]), {}),
        ("path", FULL, rad(54, 52, 46, [(0, alpha(P["glow"], .42)), (0.55, alpha(P["glow"], .12)), (1, alpha(P["glow"], 0))]), {}),
        ("path", FULL, rad(80, 88, 40, [(0, alpha(P["glow2"], .30)), (1, alpha(P["glow2"], 0))]), {}),
        ("path", FULL, rad(54, 54, 76, [(0.6, "#00000000"), (1, "#59000000")]), {}),
    ]

def foreground_nodes(P, mono=False):
    bx0, by0, bx1, by1 = BACK["box"]
    fx0, fy0, fx1, fy1 = FRONT["box"]
    ox, oy, orr = ORB["cx"], ORB["cy"], ORB["r"]
    st = FRONT["stroke"]
    n = []
    if mono:
        W = "#FFFFFFFF"
        n.append(("path", rr(*BACK["box"], BACK["r"]), W, dict(fill_alpha=0.32)))
        outer = rr(*FRONT["box"], FRONT["r"])
        inner = rr(*inset(FRONT["box"], st), FRONT["r"] - st*0.55)
        n.append(("path", f"{outer} {inner}", W, dict(even_odd=True)))
        # orb: ring + core, separated by a transparent gap (even-odd of 3 circles)
        n.append(("path", " ".join([circle(ox, oy, orr), circle(ox, oy, orr-1.7), circle(ox, oy, orr-3.5)]), W, dict(even_odd=True)))
        for w in WAVES:
            n.append(("stroke", arc(ox, oy, w["r"], w["a0"], w["a1"]), W, w["w"], dict(stroke_alpha=w["alpha"])))
        n.append(("stroke", arc(ox, oy, WAVES[0]["r"], LEFT_ARC["a0"], LEFT_ARC["a1"]), W, WAVES[0]["w"], dict(stroke_alpha=LEFT_ARC["alpha"])))
        n.append(("path", sparkle(SPARK["cx"], SPARK["cy"], SPARK["R"]), W, {}))
        n.append(("path", sparkle(SPARK2["cx"], SPARK2["cy"], SPARK2["R"]), W, dict(fill_alpha=0.85)))
    else:
        n.append(("path", circle(SHADOW["cx"], SHADOW["cy"], SHADOW["r"]),
                  rad(SHADOW["cx"], SHADOW["cy"], SHADOW["r"], [(0.35, "#59000000"), (1, "#00000000")]), {}))
        # rear plate: layered container depth
        n.append(("path", rr(*BACK["box"], BACK["r"]),
                  lin(bx0, by0, bx1, by1, [(0, alpha(P["back_a"], .50)), (1, alpha(P["back_b"], .34))]), {}))
        n.append(("stroke", rr(*inset(BACK["box"], .55), BACK["r"]-.55),
                  lin(bx0, by0, bx1, by1, [(0, alpha(P["frame_a"], .80)), (1, alpha(P["frame_c"], .40))]), 1.1, {}))
        # front portal: dark glass interior + luminous gradient frame
        glass_box = rr(*inset(FRONT["box"], st/2), FRONT["r"] - st/2)
        n.append(("path", glass_box, P["glass"], dict(fill_alpha=0.62)))
        n.append(("path", glass_box, lin(fx0, fy0, fx1, fy1, [(0, "#3DFFFFFF"), (0.5, "#14BFE9FF"), (1, "#339B7BFF")]), {}))
        n.append(("stroke", glass_box, lin(fx0, fy0, fx1, fy1, [(0, P["frame_a"]), (0.5, P["frame_b"]), (1, P["frame_c"])]), st, {}))
        n.append(("stroke", rr(*inset(FRONT["box"], st+0.9), FRONT["r"] - st - 0.6),
                  lin(fx0, fy0, fx1, fy1, [(0, "#8CFFFFFF"), (1, "#00FFFFFF")]), 0.7, {}))
        # halo + orb
        n.append(("path", circle(ox, oy, orr*2.0),
                  rad(ox, oy, orr*2.0, [(0, alpha(P["orb_b"], .50)), (0.5, alpha(P["orb_c"], .20)), (1, alpha(P["orb_c"], 0))]), {}))
        n.append(("path", circle(ox, oy, orr),
                  rad(ox-3.4, oy-4.0, orr*1.25, [(0, P["orb_a"]), (0.32, P["orb_b"]), (0.72, P["orb_c"]), (1, P["orb_d"])]), {}))
        n.append(("path", circle(ox, oy, orr), rad(ox, oy, orr, [(0.82, "#00FFFFFF"), (1, "#73FFFFFF")]), {}))
        n.append(("path", rot_ellipse_path(ox-3.3, oy-4.4, 3.4, 2.0, -35), "#C4FFFFFF", {}))
        # voice resonance arcs
        for w in WAVES:
            n.append(("stroke", arc(ox, oy, w["r"], w["a0"], w["a1"]),
                      lin(ox, oy-20, ox, oy+20, [(0, P["frame_a"]), (1, P["wave_end"])]), w["w"], dict(stroke_alpha=w["alpha"])))
        n.append(("stroke", arc(ox, oy, WAVES[0]["r"], LEFT_ARC["a0"], LEFT_ARC["a1"]), P["frame_a"], WAVES[0]["w"], dict(stroke_alpha=LEFT_ARC["alpha"])))
        # AI sparkles
        n.append(("path", sparkle(SPARK["cx"], SPARK["cy"], SPARK["R"]), P["spark"], {}))
        n.append(("path", sparkle(SPARK2["cx"], SPARK2["cy"], SPARK2["R"]), P["spark"], dict(fill_alpha=0.85)))
    return [("group", n, FG_SCALE)]

def agent_icon_nodes(P):
    """AgentOS: same artwork, sibling palette, self-contained rounded square (legacy vector icon)."""
    tile = rr(2, 2, 106, 106, 24)
    bg = [("clip", tile, background_nodes(P))]
    # crisp glass rim so the obsidian tile stays defined on dark wallpapers
    rim_box = rr(2.9, 2.9, 105.1, 105.1, 23.1)
    rim = [("stroke", rim_box, lin(2, 2, 106, 106, [(0, "#B3FFFFFF"), (0.45, "#4DFFFFFF"), (1, "#26FFFFFF")]), 1.8, {})]
    return bg + rim + foreground_nodes(P, mono=False)

# ------------------------------------------------------------------ Android XML emitter
_gid = [0]

def _grad_xml(g, indent):
    pad = " " * indent
    if g["kind"] == "linear":
        head = f'{pad}<gradient android:type="linear" android:startX="{f(g["x0"])}" android:startY="{f(g["y0"])}" android:endX="{f(g["x1"])}" android:endY="{f(g["y1"])}">'
    else:
        head = f'{pad}<gradient android:type="radial" android:centerX="{f(g["cx"])}" android:centerY="{f(g["cy"])}" android:gradientRadius="{f(g["r"])}">'
    items = "\n".join(f'{pad}    <item android:offset="{f(o)}" android:color="{c}" />' for o, c in g["stops"])
    return f"{head}\n{items}\n{pad}</gradient>"

def _paint_xml(attr, val, indent, lines):
    if isinstance(val, dict):
        lines.append(f'{" "*indent}<aapt:attr name="{attr}">')
        lines.append(_grad_xml(val, indent + 4))
        lines.append(f'{" "*indent}</aapt:attr>')
        return None
    return val

def emit_nodes(nodes, indent, lines):
    pad = " " * indent
    for node in nodes:
        kind = node[0]
        if kind == "group":
            _, children, s = node
            lines.append(f'{pad}<group android:pivotX="54" android:pivotY="54" android:scaleX="{s}" android:scaleY="{s}">')
            emit_nodes(children, indent + 4, lines)
            lines.append(f'{pad}</group>')
        elif kind == "clip":
            _, d, children = node
            lines.append(f'{pad}<group>')
            lines.append(f'{pad}    <clip-path android:pathData="{d}" />')
            emit_nodes(children, indent + 4, lines)
            lines.append(f'{pad}</group>')
        elif kind == "path":
            _, d, fill, o = node
            attrs = [f'android:pathData="{d}"']
            grad = isinstance(fill, dict)
            if not grad:
                attrs.append(f'android:fillColor="{fill}"')
            if o.get("fill_alpha") is not None:
                attrs.append(f'android:fillAlpha="{o["fill_alpha"]}"')
            if o.get("even_odd"):
                attrs.append('android:fillType="evenOdd"')
            if grad:
                lines.append(f'{pad}<path')
                for a in attrs:
                    lines.append(f'{pad}    {a}')
                lines[-1] += ">"
                lines.append(f'{pad}    <aapt:attr name="android:fillColor">')
                lines.append(_grad_xml(fill, indent + 8))
                lines.append(f'{pad}    </aapt:attr>')
                lines.append(f'{pad}</path>')
            else:
                lines.append(f'{pad}<path ' + " ".join(attrs) + " />")
        elif kind == "stroke":
            _, d, col, w, o = node
            attrs = [f'android:pathData="{d}"', 'android:fillColor="#00000000"', f'android:strokeWidth="{f(w)}"', 'android:strokeLineCap="round"', 'android:strokeLineJoin="round"']
            grad = isinstance(col, dict)
            if not grad:
                attrs.append(f'android:strokeColor="{col}"')
            if o.get("stroke_alpha") is not None:
                attrs.append(f'android:strokeAlpha="{o["stroke_alpha"]}"')
            if grad:
                lines.append(f'{pad}<path')
                for a in attrs:
                    lines.append(f'{pad}    {a}')
                lines[-1] += ">"
                lines.append(f'{pad}    <aapt:attr name="android:strokeColor">')
                lines.append(_grad_xml(col, indent + 8))
                lines.append(f'{pad}    </aapt:attr>')
                lines.append(f'{pad}</path>')
            else:
                lines.append(f'{pad}<path ' + " ".join(attrs) + " />")

def vector_xml(nodes, comment, size_dp=108):
    lines = ['<?xml version="1.0" encoding="utf-8"?>', f'<!-- {comment} -->',
             '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
             '    xmlns:aapt="http://schemas.android.com/aapt"',
             f'    android:width="{size_dp}dp" android:height="{size_dp}dp"',
             '    android:viewportWidth="108" android:viewportHeight="108">']
    emit_nodes(nodes, 4, lines)
    lines.append('</vector>')
    return "\n".join(lines) + "\n"

def _svg_color(c):
    return RGB(c), A(c)

def nodes_to_svg(nodes, defs):
    out = []
    for node in nodes:
        kind = node[0]
        if kind == "group":
            _, ch, s = node
            out.append(f'<g transform="translate(54 54) scale({s}) translate(-54 -54)">{nodes_to_svg(ch, defs)}</g>')
        elif kind == "clip":
            _, d, ch = node
            _gid[0] += 1; cid = f"clip{_gid[0]}"
            defs.append(f'<clipPath id="{cid}"><path d="{d}"/></clipPath>')
            out.append(f'<g clip-path="url(#{cid})">{nodes_to_svg(ch, defs)}</g>')
        elif kind in ("path", "stroke"):
            _gid[0] += 1; gid = f"g{_gid[0]}"
            if kind == "path":
                _, d, fill, o = node
                if isinstance(fill, dict):
                    defs.append(_grad_svg(gid, fill)); fa = o.get("fill_alpha", 1)
                    paint = f'fill="url(#{gid})"' + (f' fill-opacity="{fa}"' if fa != 1 else "")
                else:
                    c, a = _svg_color(fill); a *= o.get("fill_alpha", 1)
                    paint = f'fill="{c}"' + (f' fill-opacity="{a:.3f}"' if a < 0.999 else "")
                rule = ' fill-rule="evenodd"' if o.get("even_odd") else ""
                out.append(f'<path d="{d}" {paint}{rule}/>')
            else:
                _, d, col, w, o = node
                if isinstance(col, dict):
                    defs.append(_grad_svg(gid, col))
                    paint = f'stroke="url(#{gid})"'
                    a = o.get("stroke_alpha", 1)
                else:
                    c, a = _svg_color(col); a *= o.get("stroke_alpha", 1)
                    paint = f'stroke="{c}"'
                op = f' stroke-opacity="{a:.3f}"' if a < 0.999 else ""
                out.append(f'<path d="{d}" fill="none" {paint} stroke-width="{w}" stroke-linecap="round" stroke-linejoin="round"{op}/>')
    return "".join(out)

def _grad_svg(gid, g):
    stops = "".join(f'<stop offset="{o}" stop-color="{RGB(c)}" stop-opacity="{A(c):.3f}"/>' for o, c in g["stops"])
    if g["kind"] == "linear":
        return f'<linearGradient id="{gid}" gradientUnits="userSpaceOnUse" x1="{g["x0"]}" y1="{g["y0"]}" x2="{g["x1"]}" y2="{g["y1"]}">{stops}</linearGradient>'
    return f'<radialGradient id="{gid}" gradientUnits="userSpaceOnUse" cx="{g["cx"]}" cy="{g["cy"]}" r="{g["r"]}">{stops}</radialGradient>'

def render(nodes, size):
    import cairosvg
    defs = []
    body = nodes_to_svg(nodes, defs)
    svg = (f'<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="0 0 108 108">'
           f'<defs>{"".join(defs)}</defs>{body}</svg>')
    png = cairosvg.svg2png(bytestring=svg.encode(), output_width=size, output_height=size)
    return Image.open(io.BytesIO(png)).convert("RGBA")

def compose(P, size, fg=True, bg=True, mono=False):
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    if bg:
        img.alpha_composite(render(background_nodes(P), size))
    if fg:
        img.alpha_composite(render(foreground_nodes(P, mono), size))
    return img

# ------------------------------------------------------------------ masks & legacy icons
SS = 4

def mask(kind, size):
    W = size * SS
    m = Image.new("L", (W, W), 0)
    d = ImageDraw.Draw(m)
    inset_px = 18.0 / 108.0 * W          # adaptive visible area: central 72dp of 108dp
    box = (inset_px, inset_px, W - inset_px, W - inset_px)
    if kind == "circle":
        d.ellipse(box, fill=255)
    elif kind == "squircle":
        yy, xx = np.mgrid[0:W, 0:W]
        c = W / 2; R = (W - 2 * inset_px) / 2
        v = (np.abs((xx + 0.5 - c) / R) ** 4 + np.abs((yy + 0.5 - c) / R) ** 4) <= 1
        m = Image.fromarray((v * 255).astype("uint8"))
    elif kind == "rounded":
        d.rounded_rectangle(box, radius=int(16 / 108 * W), fill=255)
    elif kind == "teardrop":
        d.rounded_rectangle(box, radius=int(36 / 108 * W), fill=255)
        d.rectangle((W / 2, W / 2, W - inset_px, W - inset_px), fill=255)
    return m.resize((size, size), Image.LANCZOS)

def masked(img, kind):
    out = Image.new("RGBA", img.size, (0, 0, 0, 0))
    out.paste(img, (0, 0), mask(kind, img.size[0]))
    return out

def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)
    print("wrote", os.path.relpath(path, REPO))

def generate_resources():
    gen = "Generated by scripts/icons/generate_launcher_icons.py - edit the generator, not this file."
    write(os.path.join(AGENT_RES, "drawable", "ic_agentos.xml"),
          vector_xml(agent_icon_nodes(AGENT), gen, size_dp=48))

# ------------------------------------------------------------------ preview sheet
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

OLD_AGENT_SVG = ('<svg xmlns="http://www.w3.org/2000/svg" width="{s}" height="{s}" viewBox="0 0 48 48">'
    '<path fill="#173B34" d="M11,1 H37 Q47,1 47,11 V37 Q47,47 37,47 H11 Q1,47 1,37 V11 Q1,1 11,1 Z"/>'
    '<path fill="#D7EC97" d="M22,9 H26 V17 H22 Z M22,31 H26 V39 H22 Z M9,22 H17 V26 H9 Z M31,22 H39 V26 H31 Z M19,19 H29 V29 H19 Z"/></svg>')

def old_agent_icon(size, old_icon=None):
    import cairosvg
    # original ic_agentos.xml is an Android VectorDrawable; OLD_AGENT_SVG reproduces it exactly
    png = cairosvg.svg2png(bytestring=OLD_AGENT_SVG.format(s=size).encode())
    return Image.open(io.BytesIO(png)).convert("RGBA")

def new_agent_icon(size):
    return render(agent_icon_nodes(AGENT), size)

TEAL_AGENT = dict(
    bg_top="#FF124A42", bg_mid="#FF0B2B2B", bg_bottom="#FF051415",
    glow="#FF1FD1B0", glow2="#FF2EA8FF",
    frame_a="#FFB6FF7A", frame_b="#FF2FE0C0", frame_c="#FF1FA6E0",
    back_a="#FF2BC7A8", back_b="#FF1E8FB8",
    orb_a="#FFF4FFE6", orb_b="#FFA8FFC8", orb_c="#FF22C9A6", orb_d="#FF0C5F6E",
    glass="#FF06201F", spark="#FFFFFFFF", wave_end="#FF8FF0E0",
)

def teal_agent_icon(size):
    """previous AgentOS redesign (teal / emerald), before the black-and-white revision"""
    tile = rr(2, 2, 106, 106, 24)
    return render([("clip", tile, background_nodes(TEAL_AGENT))] + foreground_nodes(TEAL_AGENT, mono=False), size)

def build_preview(out, old_icon=None):
    W, H = 2200, 2080
    sheet = vgrad(W, H, (245, 247, 251), (227, 232, 241))
    d = ImageDraw.Draw(sheet)
    ink = (24, 32, 52, 255); sub = (84, 96, 120, 255)
    M = 80
    line_col = (196, 204, 218, 255)

    def heading(x, y, text):
        label(d, (x, y), text, 34, ink, True, "lm")

    def arrow(ax, yy):
        d.line([(ax, yy), (ax + 40, yy)], fill=(120, 132, 156, 255), width=5)
        d.polygon([(ax + 38, yy - 13), (ax + 60, yy), (ax + 38, yy + 13)], fill=(120, 132, 156, 255))

    label(d, (M, 80), "AgentOS  ·  Launcher Icon  ·  Black & White Glass", 58, ink, True, "lm")
    label(d, (M, 140), "Guest AgentOS.apk (ai.agentos.console)   ·   Layered container / portal + luminous AI voice orb   ·   Obsidian-black glass, pure white and silver", 28, sub, False, "lm")
    d.line([(M, 186), (W - M, 186)], fill=line_col, width=2)

    # ---------- Band 1: hero + history ----------
    S = 420
    hx, hy = M + 20, 250
    shadow_paste(sheet, new_agent_icon(S * 2).resize((S, S), Image.LANCZOS), (hx, hy), blur=26, alpha=120, dy=18)
    label(d, (hx + S//2, hy + S + 54), "New  ·  black & white", 32, ink, True)

    bx = 700
    heading(bx, hy + 10, "Previous versions  →  New")
    bs = 250
    by = hy + 80
    items = [(old_agent_icon(bs * 2), "Original · green"), (teal_agent_icon(bs * 2), "Previous · teal"), (new_agent_icon(bs * 2), "New · black & white")]
    step = bs + 120
    for i, (ic, nm) in enumerate(items):
        x = bx + i * step
        shadow_paste(sheet, ic.resize((bs, bs), Image.LANCZOS), (x, by), blur=12, alpha=80)
        label(d, (x + bs//2, by + bs + 42), nm, 26, ink if i == 2 else sub, i == 2)
        if i < 2:
            arrow(x + bs + 30, by + bs//2)

    tx = bx
    lines = ["Same layered geometry: two offset rounded-square frames form a container / portal around a glowing orb,",
             "with voice resonance arcs and AI sparkles. Recoloured to a restrained black-and-white glass palette:",
             "obsidian base, crisp glass rim, silver-to-white layered strokes and a luminous white orb."]
    for i, line in enumerate(lines):
        label(d, (tx, by + bs + 100 + i * 38), line, 25, sub, False, "lm")

    d.line([(M, 820), (W - M, 820)], fill=line_col, width=2)

    # ---------- Band 2: light / dark backgrounds ----------
    b2 = 870
    heading(M, b2, "Light vs dark home-screen background")
    pw, ph = 980, 400
    for i, (top, bot, tc) in enumerate([((236, 242, 250), (206, 222, 240), (40, 50, 70, 255)),
                                        ((28, 30, 40), (10, 11, 16), (225, 230, 240, 255))]):
        wp = vgrad(pw, ph, top, bot); wd = ImageDraw.Draw(wp)
        trio = [(old_agent_icon(480), "Original"), (teal_agent_icon(480), "Previous · teal"), (new_agent_icon(480), "New · B&W")]
        for j, (ic, nm) in enumerate(trio):
            x = 95 + j * 300
            wp.alpha_composite(ic.resize((210, 210), Image.LANCZOS), (x, 65))
            wd.text((x + 105, 322), nm, font=font(26), fill=tc, anchor="mm")
        sheet.alpha_composite(rounded_panel(wp), (M + i * (pw + 80), b2 + 44))

    d.line([(M, 1380), (W - M, 1380)], fill=line_col, width=2)

    # ---------- Band 3: small sizes (drawn at their true pixel size) ----------
    cy = 1420
    heading(M, cy, "Small launcher sizes at true pixel size  ·  top: previous teal, bottom: new black & white")
    panel_w, panel_h = W - 2 * M, 560
    half = panel_w // 2
    panel = Image.new("RGBA", (panel_w, panel_h), (0, 0, 0, 0))
    panel.alpha_composite(vgrad(half, panel_h, (236, 242, 250), (214, 226, 242)), (0, 0))
    panel.alpha_composite(vgrad(panel_w - half, panel_h, (30, 32, 42), (12, 13, 18)), (half, 0))
    pdr = ImageDraw.Draw(panel)
    old_big = teal_agent_icon(768)
    new_big = new_agent_icon(768)
    sizes = (48, 72, 96, 144, 192)
    gap = 44
    total = sum(sizes) + gap * (len(sizes) - 1)
    row_before_bottom, row_after_bottom = 262, 520
    for off, tc, nm in [(0, (40, 50, 70, 255), "Light"), (half, (225, 230, 240, 255), "Dark")]:
        half_w = half if off == 0 else panel_w - half
        tag_w = 130
        area_x = off + tag_w + 20
        x = area_x + (off + half_w - 30 - area_x - total) / 2
        pdr.text((off + 30, (row_before_bottom - 192 + row_before_bottom) / 2), "Teal", font=font(24), fill=tc, anchor="lm")
        pdr.text((off + 30, row_after_bottom - 96), "B&W", font=font(24), fill=tc, anchor="lm")
        pdr.text((off + 30, 34), nm, font=font(24, True), fill=tc, anchor="lm")
        for px in sizes:
            cx = x + px / 2
            panel.alpha_composite(old_big.resize((px, px), Image.LANCZOS), (int(x), row_before_bottom - px))
            panel.alpha_composite(new_big.resize((px, px), Image.LANCZOS), (int(x), row_after_bottom - px))
            pdr.text((cx, row_after_bottom + 24), f"{px}px", font=font(20), fill=tc, anchor="mm")
            x += px + gap
    sheet.alpha_composite(rounded_panel(panel, 30), (M, cy + 40))

    sheet.convert("RGB").save(out, optimize=True)
    print("preview", out)

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--preview", help="also write a preview sheet PNG to this path")
    ap.add_argument("--old-icon", help="original ic_agentos.xml (for before/after)")
    ap.add_argument("--no-resources", action="store_true")
    args = ap.parse_args()
    if not args.no_resources:
        generate_resources()
    if args.preview:
        build_preview(args.preview, args.old_icon)


