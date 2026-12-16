#!/usr/bin/env python3
"""Generate Android launcher and in-app icons from docs/branding/anlix-logo.png."""
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "docs" / "branding" / "anlix-logo.png"
RES = ROOT / "app" / "src" / "main" / "res"

DENSITIES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}


def load_badge() -> Image.Image:
    image = Image.open(SOURCE).convert("RGBA")
    alpha = image.getchannel("A")
    bbox = alpha.point(lambda value: 255 if value > 10 else 0).getbbox()
    if bbox is None:
        raise SystemExit(f"No visible pixels found in {SOURCE}")

    left, top, right, bottom = bbox
    side = max(right - left, bottom - top)
    center_x = (left + right) / 2
    center_y = (top + bottom) / 2
    box = (
        round(center_x - side / 2),
        round(center_y - side / 2),
        round(center_x + side / 2),
        round(center_y + side / 2),
    )

    square = Image.new("RGBA", (side, side), (0, 0, 0, 0))
    crop = image.crop(
        (max(0, box[0]), max(0, box[1]), min(image.width, box[2]), min(image.height, box[3]))
    )
    square.paste(crop, (max(0, -box[0]), max(0, -box[1])))
    return square


def render(badge: Image.Image, size: int, fill: float, background=None) -> Image.Image:
    canvas = Image.new("RGBA", (size, size), background or (0, 0, 0, 0))
    diameter = max(1, round(size * fill))
    scaled = badge.resize((diameter, diameter), Image.LANCZOS)
    canvas.alpha_composite(scaled, ((size - diameter) // 2, (size - diameter) // 2))
    return canvas


def save(image: Image.Image, relative: str) -> None:
    target = RES / relative
    target.parent.mkdir(parents=True, exist_ok=True)
    image.save(target, optimize=True)
    print(f"{target.relative_to(ROOT)}  {image.width}x{image.height}")


def main() -> None:
    badge = load_badge()

    save(render(badge, 512, 0.94), "drawable/ic_app_logo.png")

    for density, size in DENSITIES.items():
        legacy = render(badge, size, 0.96)
        save(legacy, f"mipmap-{density}/ic_launcher.png")
        save(legacy.copy(), f"mipmap-{density}/ic_launcher_round.png")

        adaptive = round(size * 108 / 48)
        save(
            render(badge, adaptive, 68 / 108),
            f"mipmap-{density}/ic_launcher_foreground.png",
        )


if __name__ == "__main__":
    main()
