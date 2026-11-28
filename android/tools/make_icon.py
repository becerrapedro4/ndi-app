"""Genera el ícono legacy (PNG por densidad) de NDI App.

El wordmark usa los trazados del isotipo NDI oficial (N, D e I) y el mismo
encuadre que el vector adaptativo de res/drawable/ic_launcher_foreground.xml
(viewport 108x108).
"""
import os
import re

from PIL import Image, ImageDraw

ROOT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res")
S = 1024
K = S / 108.0  # escala del viewport del vector
SS = 3  # supermuestreo para bordes suaves

WHITE = (238, 246, 255)
BLUE = (79, 169, 255)

# Wordmark oficial (NDI Tools) dentro de su viewBox 0 0 234 41.
PATH_N = (
    "M0.642578,0 L0.642578,40 L10.4655,40 L10.4655,23.0993 "
    "C10.4655,22.0397 11.1026,21.298 12.1115,21.298 "
    "C12.961,21.298 13.5451,21.7748 14.5008,23.2583 "
    "L25.067,40 L35.7926,40 L35.7926,0 L25.9697,0 L25.9697,17.1126 "
    "C25.9697,18.1722 25.3325,18.9139 24.3237,18.9139 "
    "C23.4741,18.9139 22.8901,18.4371 21.9343,16.9536 L11.3681,0 Z"
)
PATH_D = (
    "M74.6725,19.9735 C74.6725,8.95364 65.3806,0 54.0179,0 "
    "L38.1951,0 L38.1951,40 L54.0179,40 "
    "C65.4337,40 74.6725,30.9934 74.6725,19.9735 Z "
    "M64.5841,19.9205 C64.5841,26.3311 59.8585,30.9934 53.3807,30.9934 "
    "L49.3016,30.9934 C48.5927,30.9934 48.018,30.4199 48.018,29.7126 "
    "L48.018,10.2874 C48.018,9.58007 48.5927,9.00662 49.3016,9.00662 "
    "L53.3807,9.00662 C59.8585,9.00662 64.5841,13.6689 64.5841,19.9205 Z"
)
PATH_I = "M76.804,0 L76.804,40 L86.6268,40 L86.6268,0 Z"

# Encuadre: 56/85.98 de ancho, centrado en el lienzo de 108.
SCALE = 0.6749
TX = 24.55
TY = 40.50

TOKEN = re.compile(r"[MmLlHhVvCcZz]|-?\d*\.?\d+")


def subpaths(d):
    """Convierte un path SVG (M, L, H, V, C, Z absolutos) en polígonos."""
    tokens = TOKEN.findall(d)
    out = []
    current = []
    x = y = 0.0
    start = (0.0, 0.0)
    i = 0

    def curve(x0, y0, x1, y1, x2, y2, x3, y3, steps=24):
        pts = []
        for step in range(1, steps + 1):
            t = step / steps
            u = 1 - t
            pts.append((
                u**3 * x0 + 3 * u * u * t * x1 + 3 * u * t * t * x2 + t**3 * x3,
                u**3 * y0 + 3 * u * u * t * y1 + 3 * u * t * t * y2 + t**3 * y3,
            ))
        return pts

    while i < len(tokens):
        cmd = tokens[i]
        i += 1
        if cmd in "Mm":
            if current:
                out.append(current)
            x, y = float(tokens[i]), float(tokens[i + 1])
            i += 2
            start = (x, y)
            current = [(x, y)]
        elif cmd in "Ll":
            x, y = float(tokens[i]), float(tokens[i + 1])
            i += 2
            current.append((x, y))
        elif cmd in "Hh":
            x = float(tokens[i])
            i += 1
            current.append((x, y))
        elif cmd in "Vv":
            y = float(tokens[i])
            i += 1
            current.append((x, y))
        elif cmd in "Cc":
            pts = [float(v) for v in tokens[i:i + 6]]
            i += 6
            current.extend(curve(x, y, *pts))
            x, y = pts[4], pts[5]
        elif cmd in "Zz":
            current.append(start)
            out.append(current)
            current = []
    if current:
        out.append(current)
    return out


def wordmark(img):
    """Dibuja el isotipo con los trazados oficiales, no con trazos a mano."""
    side = S * SS
    masks = {
        "white": Image.new("L", (side, side), 0),
        "blue": Image.new("L", (side, side), 0),
    }
    for path, color in ((PATH_N, "white"), (PATH_D, "white"), (PATH_I, "blue")):
        target = masks[color]
        draw = ImageDraw.Draw(target)
        for index, polygon in enumerate(subpaths(path)):
            points = [
                ((TX + SCALE * x) * K * SS, (TY + SCALE * y) * K * SS)
                for x, y in polygon
            ]
            # even-odd: el contador de la D es el segundo contorno del path.
            draw.polygon(points, fill=255 if index % 2 == 0 else 0)
    overlay = Image.new("RGBA", (side, side), (0, 0, 0, 0))
    overlay.paste(Image.new("RGBA", (side, side), WHITE + (255,)), (0, 0), masks["white"])
    overlay.paste(Image.new("RGBA", (side, side), BLUE + (255,)), (0, 0), masks["blue"])
    overlay = overlay.resize((S, S), Image.LANCZOS)
    return Image.alpha_composite(img.convert("RGBA"), overlay)


def background():
    img = Image.new("RGB", (S, S))
    draw = ImageDraw.Draw(img)
    top, bottom = (14, 44, 74), (4, 15, 27)
    for y in range(S):
        t = y / (S - 1)
        draw.line(
            [(0, y), (S, y)],
            fill=tuple(int(top[i] + (bottom[i] - top[i]) * t) for i in range(3)),
        )

    # Halo azul detrás del wordmark.
    glow = Image.new("L", (S, S), 0)
    gdraw = ImageDraw.Draw(glow)
    cx, cy = S * 0.5, S * 0.36
    radius = S * 0.66
    steps = 96
    for i in range(steps, 0, -1):
        t = i / steps
        r = radius * t
        alpha = int(150 * (1 - t) ** 2)
        gdraw.ellipse([cx - r, cy - r, cx + r, cy + r], fill=alpha)
    accent = Image.new("RGB", (S, S), (34, 118, 200))
    img = Image.composite(accent, img, glow.point(lambda v: int(v * 0.75)))
    return img


def rounded(img, radius_ratio=0.22):
    mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        [0, 0, S - 1, S - 1], radius=int(S * radius_ratio), fill=255
    )
    out = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out


def main():
    icon = wordmark(rounded(background()))
    for density, size in {
        "mdpi": 48,
        "hdpi": 72,
        "xhdpi": 96,
        "xxhdpi": 144,
        "xxxhdpi": 192,
    }.items():
        folder = os.path.join(ROOT, "mipmap-" + density)
        os.makedirs(folder, exist_ok=True)
        scaled = icon.resize((size, size), Image.LANCZOS)
        scaled.save(os.path.join(folder, "ic_launcher.png"))
        scaled.save(os.path.join(folder, "ic_launcher_round.png"))
    icon.resize((512, 512), Image.LANCZOS).save(
        os.path.join(os.path.dirname(__file__), "..", "..", "web", "app-icon.png")
    )
    print("íconos generados")


if __name__ == "__main__":
    main()
