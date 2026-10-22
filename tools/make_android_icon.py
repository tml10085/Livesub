"""把 B4 星空渐变图标生成为安卓自适应图标（矢量），并输出同样形状的 SVG 用来核对。

用法：python3 make_android_icon.py <res 目录> <核对图输出目录>
"""
import importlib.util
import io
import math
import sys
from pathlib import Path

import cairosvg
from PIL import Image, ImageDraw

RES = Path(sys.argv[1])
CHECK = Path(sys.argv[2])
CHECK.mkdir(parents=True, exist_ok=True)

# 复用 v3 里的月牙几何（导入时它会顺便重画预览，无害）
here = Path(__file__).parent
sys.argv = [sys.argv[0], str(CHECK)]
spec = importlib.util.spec_from_file_location("v3", here / "icon_geometry.py")
v3 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(v3)


def circle_d(cx, cy, r):
    return f"M{cx - r:.2f},{cy} a{r},{r} 0 1 0 {2 * r:.2f},0 a{r},{r} 0 1 0 {-2 * r:.2f},0 z"


def rrect_d(x, y, w, h):
    r = h / 2
    return f"M{x + r:.2f},{y} h{w - 2 * r:.2f} a{r},{r} 0 0 1 0,{h} h{-(w - 2 * r):.2f} a{r},{r} 0 0 1 0,{-h} z"


def bubble_d(x, y, w, h, rad, tail_x, tail_w, tail_h):
    return (
        f"M{x + rad},{y} h{w - 2 * rad} a{rad},{rad} 0 0 1 {rad},{rad} "
        f"v{h - 2 * rad} a{rad},{rad} 0 0 1 -{rad},{rad} h-{x + w - rad - tail_x - tail_w} "
        f"l-{tail_w},{tail_h} v-{tail_h} h-{tail_x - x - rad} a{rad},{rad} 0 0 1 -{rad},-{rad} "
        f"v-{h - 2 * rad} a{rad},{rad} 0 0 1 {rad},-{rad} z"
    )


def rays_d(cx, cy, r, gap, length, n=8):
    segs = []
    for i in range(n):
        a = 2 * math.pi * i / n
        x1, y1 = cx + (r + gap) * math.cos(a), cy + (r + gap) * math.sin(a)
        x2, y2 = cx + (r + gap + length) * math.cos(a), cy + (r + gap + length) * math.sin(a)
        segs.append(f"M{x1:.2f},{y1:.2f} L{x2:.2f},{y2:.2f}")
    return " ".join(segs)


def moon_d(cx, cy, r):
    pts = v3.crescent_points(cx, cy, r, cx + 0.5 * r, cy - 0.35 * r, 0.85 * r)
    return "M" + " L".join(f"{x:.2f},{y:.2f}" for x, y in pts) + " Z"


# ---- B4 的几何（与预览完全一致）----
BG_START, BG_END = "#4FA8FF", "#3438A8"
STARS = [(76, 27, 1.2, 0.9), (84, 36, 0.9, 0.7), (70, 22, 0.7, 0.6), (30, 82, 0.8, 0.5), (80, 80, 1.0, 0.6)]
BUBBLE = bubble_d(25, 33, 58, 38, 9, 42, 10, 9)
SUN_DISC = circle_d(43, 46, 4.6)
SUN_RAYS = rays_d(43, 46, 4.6, 1.9, 2.4)
MOON = moon_d(66, 46, 6.4)
BAR = rrect_d(35, 59, 38, 4.6)
SUN_COLOR, MOON_COLOR, BAR_COLOR = "#FFC23D", "#3438A8", "#9DB5FF"


def hex_argb(c, alpha=1.0):
    return "#%02X%s" % (round(alpha * 255), c.lstrip("#").upper())


# ---- 安卓资源 ----
background = f"""<?xml version="1.0" encoding="utf-8"?>
<!-- 图标背景：天蓝到深靛蓝渐变 + 几颗小星星（由 make_android_icon.py 生成） -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path android:pathData="M0,0 H108 V108 H0 Z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="0"
                android:startY="0"
                android:endX="108"
                android:endY="108"
                android:startColor="{BG_START}"
                android:endColor="{BG_END}" />
        </aapt:attr>
    </path>
""" + "".join(
    f'    <path android:fillColor="#FFFFFF" android:fillAlpha="{o}" android:pathData="{circle_d(x, y, r)}" />\n'
    for x, y, r, o in STARS
) + "</vector>\n"

foreground = f"""<?xml version="1.0" encoding="utf-8"?>
<!-- 图标前景：白色字幕气泡，里面太阳、月牙和一条字幕线（由 make_android_icon.py 生成） -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path android:fillColor="#FFFFFF" android:pathData="{BUBBLE}" />
    <path android:fillColor="{SUN_COLOR}" android:pathData="{SUN_DISC}" />
    <path
        android:pathData="{SUN_RAYS}"
        android:strokeColor="{SUN_COLOR}"
        android:strokeLineCap="round"
        android:strokeWidth="2" />
    <path android:fillColor="{MOON_COLOR}" android:pathData="{MOON}" />
    <path android:fillColor="{BAR_COLOR}" android:pathData="{BAR}" />
</vector>
"""

def ray_capsules_d(cx, cy, r, gap, length, width=2.0, n=8, steps=6):
    """太阳光芒的填充轮廓（圆头短条），用于单色图标里挖空。"""
    shapes = []
    hw = width / 2
    for i in range(n):
        a = 2 * math.pi * i / n
        ux, uy = math.cos(a), math.sin(a)          # 光芒方向
        px, py = -uy, ux                            # 垂直方向
        x1, y1 = cx + (r + gap) * ux, cy + (r + gap) * uy
        x2, y2 = cx + (r + gap + length) * ux, cy + (r + gap + length) * uy
        pts = []
        # 外端半圆
        for k in range(steps + 1):
            t = -math.pi / 2 + math.pi * k / steps
            pts.append((x2 + hw * (math.cos(t) * ux + math.sin(t) * px), y2 + hw * (math.cos(t) * uy + math.sin(t) * py)))
        # 内端半圆
        for k in range(steps + 1):
            t = math.pi / 2 + math.pi * k / steps
            pts.append((x1 + hw * (math.cos(t) * ux + math.sin(t) * px), y1 + hw * (math.cos(t) * uy + math.sin(t) * py)))
        shapes.append("M" + " L".join(f"{x:.2f},{y:.2f}" for x, y in pts) + " Z")
    return " ".join(shapes)


# 单色图标（安卓 13 主题图标）和通知栏小图标：气泡剪影，太阳（含光芒）、月牙、字幕线挖空
mono_path = f"{BUBBLE} {SUN_DISC} {ray_capsules_d(43, 46, 4.6, 1.9, 2.4)} {MOON} {BAR}"
monochrome = f"""<?xml version="1.0" encoding="utf-8"?>
<!-- 单色主题图标：气泡剪影，太阳、月牙、字幕线挖空（由 make_android_icon.py 生成） -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:fillColor="#FFFFFFFF"
        android:fillType="evenOdd"
        android:pathData="{mono_path}" />
</vector>
"""

# 通知栏图标：只取气泡附近的区域（x 21~87，y 21~87），24dp
notification = f"""<?xml version="1.0" encoding="utf-8"?>
<!-- 通知栏小图标：白色气泡剪影（由 make_android_icon.py 生成） -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="66"
    android:viewportHeight="66">
    <group
        android:translateX="-21"
        android:translateY="-21">
        <path
            android:fillColor="#FFFFFFFF"
            android:fillType="evenOdd"
            android:pathData="{mono_path}" />
    </group>
</vector>
"""

adaptive = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
"""

(RES / "drawable").mkdir(parents=True, exist_ok=True)
(RES / "mipmap-anydpi-v26").mkdir(parents=True, exist_ok=True)
(RES / "drawable/ic_launcher_background.xml").write_text(background)
(RES / "drawable/ic_launcher_foreground.xml").write_text(foreground)
(RES / "drawable/ic_launcher_monochrome.xml").write_text(monochrome)
(RES / "drawable/ic_notification.xml").write_text(notification)
(RES / "mipmap-anydpi-v26/ic_launcher.xml").write_text(adaptive)

# ---- 核对：用同样的 path 字符串画 SVG，渲染出来跟预览对比 ----
check_svg = f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">
<defs><linearGradient id="s" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2="108" y2="108">
<stop offset="0" stop-color="{BG_START}"/><stop offset="1" stop-color="{BG_END}"/></linearGradient></defs>
<path d="M0,0 H108 V108 H0 Z" fill="url(#s)"/>
""" + "".join(
    f'<path fill="#FFFFFF" fill-opacity="{o}" d="{circle_d(x, y, r)}"/>' for x, y, r, o in STARS
) + f"""
<path fill="#FFFFFF" d="{BUBBLE}"/>
<path fill="{SUN_COLOR}" d="{SUN_DISC}"/>
<path d="{SUN_RAYS}" stroke="{SUN_COLOR}" stroke-width="2" stroke-linecap="round" fill="none"/>
<path fill="{MOON_COLOR}" d="{MOON}"/>
<path fill="{BAR_COLOR}" d="{BAR}"/>
</svg>"""
mono_svg = f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="21 21 66 66">
<rect x="21" y="21" width="66" height="66" fill="#333"/>
<path fill="#FFFFFF" fill-rule="evenodd" d="{mono_path}"/></svg>"""


def png(svg, px):
    return Image.open(io.BytesIO(cairosvg.svg2png(bytestring=svg.encode(), output_width=px, output_height=px))).convert("RGBA")


TILE = 300
big = png(check_svg, TILE * 108 // 72)
off = (big.width - TILE) // 2
icon = big.crop((off, off, off + TILE, off + TILE))
mask = Image.new("L", (TILE, TILE), 0)
ImageDraw.Draw(mask).rounded_rectangle((0, 0, TILE - 1, TILE - 1), radius=int(TILE * 0.24), fill=255)
sheet = Image.new("RGB", (TILE * 2 + 90, TILE + 60), (244, 245, 247))
sheet.paste(icon, (30, 30), mask)
sheet.paste(png(mono_svg, TILE), (TILE + 60, 30))
sheet.save(CHECK / "android_icon_check.png")
print("ok")
