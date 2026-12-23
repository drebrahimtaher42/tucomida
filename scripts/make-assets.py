"""Builds the source art for @capacitor/assets and www/emblem.png from icon-512.png.

Run: python scripts/make-assets.py && npm run assets
"""
from collections import deque
import math
from pathlib import Path
from PIL import Image

GREEN = (40, 102, 26, 255)  # #28661A
GREEN_RGB = (40, 102, 26)
ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "assets"
WWW = ROOT / "www"


def color_dist(r, g, b, target):
    dr = r - target[0]
    dg = g - target[1]
    db = b - target[2]
    return math.sqrt(dr * dr + dg * dg + db * db)


def extract_emblem(src_img: Image.Image) -> Image.Image:
    """Flood-fill exterior forest-green background from image edges to transparent,
    leaving the inner green ring untouched, then gently feather outer edge pixels."""
    img = src_img.convert("RGBA")
    w, h = img.size
    pixels = img.load()

    visited = [[False] * w for _ in range(h)]
    exterior = [[False] * w for _ in range(h)]
    q = deque()

    def try_seed(x, y):
        if visited[y][x]:
            return
        r, g, b, _ = pixels[x, y]
        if color_dist(r, g, b, GREEN_RGB) < 45:
            visited[y][x] = True
            exterior[y][x] = True
            q.append((x, y))

    for x in range(w):
        try_seed(x, 0)
        try_seed(x, h - 1)
    for y in range(h):
        try_seed(0, y)
        try_seed(w - 1, y)

    while q:
        x, y = q.popleft()
        for nx, ny in ((x - 1, y), (x + 1, y), (x, y - 1), (x, y + 1)):
            if 0 <= nx < w and 0 <= ny < h and not visited[ny][nx]:
                visited[ny][nx] = True
                r, g, b, _ = pixels[nx, ny]
                if color_dist(r, g, b, GREEN_RGB) < 45:
                    exterior[ny][nx] = True
                    q.append((nx, ny))

    # Clear exterior pixels
    for y in range(h):
        for x in range(w):
            if exterior[y][x]:
                pixels[x, y] = (0, 0, 0, 0)

    # Softly feather 1-2px transition pixels bordering the exterior background
    for pass_idx in range(2):
        updates = []
        threshold = 70 if pass_idx == 0 else 55
        for y in range(1, h - 1):
            for x in range(1, w - 1):
                r, g, b, a = pixels[x, y]
                if a == 0:
                    continue
                d = color_dist(r, g, b, GREEN_RGB)
                if d < threshold:
                    neighbors_clear = sum(
                        1
                        for nx, ny in ((x - 1, y), (x + 1, y), (x, y - 1), (x, y + 1))
                        if pixels[nx, ny][3] == 0
                    )
                    if neighbors_clear > 0:
                        factor = max(0.0, min(1.0, (d - 20.0) / max(1.0, threshold - 20.0)))
                        new_a = int(round(a * factor))
                        updates.append((x, y, (r, g, b, new_a)))
        for x, y, rgba in updates:
            pixels[x, y] = rgba

    bbox = img.getbbox()
    if bbox:
        img = img.crop(bbox)
    return img


def compose(size: int, emblem: Image.Image, target_height: int, background) -> Image.Image:
    canvas = Image.new("RGBA", (size, size), background)
    aspect = emblem.width / max(1, emblem.height)
    eh = target_height
    ew = round(eh * aspect)
    if ew > round(size * 0.85):
        ew = round(size * 0.85)
        eh = round(ew / aspect)
    art = emblem.resize((ew, eh), Image.LANCZOS)
    canvas.alpha_composite(art, ((size - ew) // 2, (size - eh) // 2))
    return canvas


def main():
    src_path = ASSETS / "tucomida-icon-source.png"
    src = Image.open(src_path)
    emblem = extract_emblem(src)

    WWW.mkdir(parents=True, exist_ok=True)
    ASSETS.mkdir(parents=True, exist_ok=True)

    # Crisp transparent emblem for local HTML shell pages (www/index.html, www/offline.html)
    compose(256, emblem, 224, (0, 0, 0, 0)).save(WWW / "emblem.png")

    # Legacy / round icon: emblem centered on TuComida forest green
    compose(1024, emblem, 660, GREEN).save(ASSETS / "icon-only.png")
    # Adaptive icon: foreground on transparent, background solid green
    compose(1024, emblem, 660, (0, 0, 0, 0)).save(ASSETS / "icon-foreground.png")
    Image.new("RGBA", (1024, 1024), GREEN).save(ASSETS / "icon-background.png")
    # Splash screens (light and dark match brand green)
    compose(2732, emblem, 680, GREEN).save(ASSETS / "splash.png")
    compose(2732, emblem, 680, GREEN).save(ASSETS / "splash-dark.png")
    print(f"ok - emblem size: {emblem.size}")


if __name__ == "__main__":
    main()
