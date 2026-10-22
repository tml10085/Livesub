"""在 A2（气泡里的日月）基础上的四个细化方案，渲染预览。"""
import importlib.util
import io
import math
import sys
from pathlib import Path

import cairosvg
from PIL import Image, ImageDraw, ImageFont

HERE = Path(__file__).parent
spec = importlib.util.spec_from_file_location("v2", HERE / "make_icons_v2.py")
OUT = Path(sys.argv[1])
OUT.mkdir(parents=True, exist_ok=True)


def sun(cx, cy, r, ray_len, gap, color, stroke=2.0, rays=8, start=0.0, end=2 * math.pi):
    parts = [f'<circle cx="{cx}" cy="{cy}" r="{r}" fill="{color}"/>']
    for i in range(rays):
        a = 2 * math.pi * i / rays
        if not (start - 1e-6 <= a <= end + 1e-6):
            continue
        x1 = cx + (r + gap) * math.cos(a)
        y1 = cy + (r + gap) * math.sin(a)
        x2 = cx + (r + gap + ray_len) * math.cos(a)
        y2 = cy + (r + gap + ray_len) * math.sin(a)
        parts.append(
            f'<path d="M{x1:.2f},{y1:.2f} L{x2:.2f},{y2:.2f}" stroke="{color}" '
            f'stroke-width="{stroke}" stroke-linecap="round" fill="none"/>'
        )
    return "\n".join(parts)


def _arc_points(cx, cy, r, a0, a1, through, n):
    """从角度 a0 走到 a1，选经过 through 角度的那一侧，返回采样点。"""
    two = 2 * math.pi
    ccw = (a1 - a0) % two          # 逆时针（角度增加）走的长度
    t = (through - a0) % two
    if t <= ccw:
        span = ccw
    else:
        span = -((a0 - a1) % two)
    return [(cx + r * math.cos(a0 + span * i / n), cy + r * math.sin(a0 + span * i / n)) for i in range(n + 1)]


def crescent_points(cx, cy, R, ox, oy, Rc, n=40):
    """外圆 (cx,cy,R) 减去切割圆 (ox,oy,Rc) 剩下的月牙轮廓点。"""
    dx, dy = ox - cx, oy - cy
    d = math.hypot(dx, dy)
    a = (R * R - Rc * Rc + d * d) / (2 * d)
    h = math.sqrt(max(R * R - a * a, 0))
    px, py = cx + a * dx / d, cy + a * dy / d
    i1 = (px - h * dy / d, py + h * dx / d)
    i2 = (px + h * dy / d, py - h * dx / d)
    ang = lambda c, p: math.atan2(p[1] - c[1], p[0] - c[0])
    away = math.atan2(-dy, -dx)                 # 外圆上远离切割圆的方向
    outer = _arc_points(cx, cy, R, ang((cx, cy), i1), ang((cx, cy), i2), away, n)
    toward = math.atan2(cy - oy, cx - ox)       # 切割圆上朝向外圆圆心的方向
    inner = _arc_points(ox, oy, Rc, ang((ox, oy), i2), ang((ox, oy), i1), toward, n)
    return outer + inner[1:-1]


def moon(cx, cy, r, color, inner=None):
    """开口朝右上的饱满月牙。"""
    pts = crescent_points(cx, cy, r, cx + 0.5 * r, cy - 0.35 * r, 0.85 * r)
    d = "M" + " L".join(f"{x:.2f},{y:.2f}" for x, y in pts) + " Z"
    return f'<path fill="{color}" d="{d}"/>'


def bubble(x, y, w, h, rad, tail_x, tail_w, tail_h, color):
    return (
        f'<path fill="{color}" d="M{x + rad},{y} h{w - 2 * rad} a{rad},{rad} 0 0 1 {rad},{rad} '
        f'v{h - 2 * rad} a{rad},{rad} 0 0 1 -{rad},{rad} h-{x + w - rad - tail_x - tail_w} '
        f'l-{tail_w},{tail_h} v-{tail_h} h-{tail_x - x - rad} a{rad},{rad} 0 0 1 -{rad},-{rad} '
        f'v-{h - 2 * rad} a{rad},{rad} 0 0 1 {rad},-{rad} z"/>'
    )


def bar(x, y, w, h, color):
    return f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{h / 2}" fill="{color}"/>'


BLUE = "#2F6BFF"
LIGHT = "#9DB5FF"
SUN = "#FFC23D"
BG_BLUE = """<linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#2F6BFF"/><stop offset="1" stop-color="#6A8DFF"/></linearGradient>
<rect width="108" height="108" fill="url(#g)"/>"""

# B1 精修：日月更大更饱满，月牙加粗，下面一长一短两条字幕线
B1 = BG_BLUE + (
    bubble(25, 33, 58, 41, 9, 42, 10, 9, "#FFFFFF")
    + sun(42, 47, 4.6, 2.4, 1.9, SUN, stroke=2.0)
    + moon(66, 47, 6.4, BLUE)
    + bar(35, 59, 38, 4.6, BLUE)
    + bar(35, 66, 24, 4.6, LIGHT)
)

# B2 日月合一：气泡中间一个圆，左半是带光芒的太阳，右半是月牙，下面一条字幕线
cx, cy, r = 54, 48, 7.5
half_sun = (
    f'<path fill="{SUN}" d="M{cx},{cy - r} A{r},{r} 0 0 0 {cx},{cy + r} Z"/>'
    + "\n".join(
        f'<path d="M{cx + (r + 2) * math.cos(a):.2f},{cy + (r + 2) * math.sin(a):.2f} '
        f'L{cx + (r + 4.6) * math.cos(a):.2f},{cy + (r + 4.6) * math.sin(a):.2f}" '
        f'stroke="{SUN}" stroke-width="2" stroke-linecap="round" fill="none"/>'
        for a in [math.pi / 2 + k * math.pi / 4 for k in range(5)]
    )
)
_hm = crescent_points(cx + 1.4, cy, r, cx + 1.4 - 0.8 * r, cy, 0.95 * r)
half_moon = f'<path fill="{BLUE}" d="M' + " L".join(f"{x:.2f},{y:.2f}" for x, y in _hm) + ' Z"/>'
B2 = BG_BLUE + (
    bubble(25, 33, 58, 41, 9, 42, 10, 9, "#FFFFFF")
    + half_sun
    + half_moon
    + bar(35, 63, 38, 4.6, LIGHT)
)

# B3 两行字幕：第一行太阳 + 字幕线，第二行月亮 + 字幕线（白天、晚上都能用）
B3 = BG_BLUE + (
    bubble(24, 34, 60, 40, 9, 42, 10, 9, "#FFFFFF")
    + sun(35, 46.5, 3.3, 1.8, 1.5, SUN, stroke=1.6)
    + bar(44, 44.2, 30, 4.6, BLUE)
    + moon(35.5, 60, 5.0, BLUE)
    + bar(44, 57.7, 20, 4.6, LIGHT)
)

# B4 星空渐变：背景从天蓝过渡到深靛蓝，右上点缀几颗星，气泡里的日月同 A2
B4_BG = """<linearGradient id="s" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#4FA8FF"/><stop offset="1" stop-color="#3438A8"/></linearGradient>
<rect width="108" height="108" fill="url(#s)"/>"""
stars = "".join(
    f'<circle cx="{x}" cy="{y}" r="{r}" fill="#FFFFFF" fill-opacity="{o}"/>'
    for x, y, r, o in [(76, 27, 1.2, 0.9), (84, 36, 0.9, 0.7), (70, 22, 0.7, 0.6), (30, 82, 0.8, 0.5), (80, 80, 1.0, 0.6)]
)
B4 = B4_BG + stars + (
    bubble(25, 33, 58, 38, 9, 42, 10, 9, "#FFFFFF")
    + sun(43, 46, 4.6, 2.4, 1.9, SUN, stroke=2.0)
    + moon(66, 46, 6.4, "#3438A8")
    + bar(35, 59, 38, 4.6, LIGHT)
)

OPTIONS = {
    "B1": ("精修版", B1),
    "B2": ("日月合一", B2),
    "B3": ("日月两行字幕", B3),
    "B4": ("星空渐变", B4),
}


def render(svg: str, px: int) -> Image.Image:
    png = cairosvg.svg2png(bytestring=svg.encode(), output_width=px, output_height=px)
    return Image.open(io.BytesIO(png)).convert("RGBA")


TILE = 260
tiles = []
for key, (label, body) in OPTIONS.items():
    svg = f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">{body}</svg>'
    (OUT / f"{key}.svg").write_text(svg)
    big = render(svg, TILE * 108 // 72)
    off = (big.width - TILE) // 2
    crop = big.crop((off, off, off + TILE, off + TILE))
    mask = Image.new("L", (TILE, TILE), 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, TILE - 1, TILE - 1), radius=int(TILE * 0.24), fill=255)
    icon = Image.new("RGBA", (TILE, TILE), (0, 0, 0, 0))
    icon.paste(crop, (0, 0), mask)
    tiles.append((key, label, icon))

pad, label_h = 40, 80
W = pad + len(tiles) * (TILE + pad)
H = pad + TILE + label_h
sheet = Image.new("RGB", (W, H), (244, 245, 247))
font = ImageFont.truetype("/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc", 30, index=2)
draw = ImageDraw.Draw(sheet)
for i, (key, label, icon) in enumerate(tiles):
    x = pad + i * (TILE + pad)
    sheet.paste(icon, (x, pad), icon)
    text = f"{key} {label}"
    tw = draw.textlength(text, font=font)
    draw.text((x + (TILE - tw) / 2, pad + TILE + 20), text, fill=(27, 29, 33), font=font)
sheet.save(OUT / "preview_v3.png")
print("ok")
