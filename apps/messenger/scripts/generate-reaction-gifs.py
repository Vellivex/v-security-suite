# SPDX-License-Identifier: GPL-3.0-or-later
"""Render Messenger's original offline reaction GIFs. Reference encoder: Pillow 13.0.0."""
from math import cos, pi, sin
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont


ASSETS = Path(__file__).resolve().parents[1] / "android/app/src/main/assets/reaction-gifs"
REACTIONS = [
    ("hello", "HELLO!", (20, 99, 105)),
    ("thanks", "THANK YOU", (63, 74, 135)),
    ("love", "LOVE IT", (143, 49, 83)),
    ("yes", "YES!", (29, 103, 81)),
    ("no", "NOPE", (133, 67, 52)),
    ("laugh", "HA HA!", (130, 84, 32)),
    ("cheers", "CHEERS!", (44, 96, 104)),
    ("wow", "WOW!", (96, 71, 140)),
    ("bravo", "BRAVO!", (118, 78, 38)),
    ("goodnight", "NIGHT!", (55, 69, 111)),
]
CREAM = (255, 249, 229)
GOLD = (251, 202, 116)
INK = (47, 48, 53)


def frame(key, label, color, index):
    canvas = Image.new("RGB", (160, 112), color)
    draw = ImageDraw.Draw(canvas)
    phase = index * pi / 6
    y = 43 + round(sin(phase) * 3)
    if key == "love":
        points = []
        radius = 1.28 + cos(phase) * 0.12
        for i in range(65):
            angle = i * 2 * pi / 64
            height = 13 * cos(angle) - 5 * cos(2 * angle) - 2 * cos(3 * angle) - cos(4 * angle)
            points.append((80 + radius * 16 * sin(angle) ** 3, y - radius * height))
        draw.polygon(points, fill=CREAM)
    elif key == "goodnight":
        draw.ellipse((61, y - 23, 104, y + 17), fill=GOLD)
        draw.ellipse((76, y - 28, 110, y + 7), fill=color)
        for x, h in [(50, 30), (107, 33), (44, 59)]:
            radius = 2 + int((1 + sin(phase + x)) * 1.2)
            draw.polygon([(x, h - radius), (x + radius, h), (x, h + radius), (x - radius, h)], fill=CREAM)
    else:
        draw.ellipse((57, y - 23, 103, y + 22), fill=GOLD)
        for x in [70, 89]:
            if key in ("laugh", "cheers", "bravo"):
                draw.arc((x - 4, y - 7, x + 4, y + 1), 190, 355, fill=INK, width=2)
            else:
                draw.ellipse((x - 2, y - 6, x + 2, y - 1), fill=INK)
        if key == "wow":
            draw.ellipse((76, y + 3, 85, y + 14), fill=INK)
        elif key == "no":
            draw.line((73, y + 9, 87, y + 7), fill=INK, width=3)
        else:
            draw.arc((68, y - 1, 92, y + 15), 7, 175, fill=INK, width=3)
        for j in range(4):
            angle = j * pi / 2 + phase * 0.2
            x = 80 + int(33 * cos(angle))
            h = y + int(26 * sin(angle))
            draw.ellipse((x - 1, h - 1, x + 1, h + 1), fill=CREAM)
    draw.text((80, 89), label, fill=CREAM, anchor="mm", font=ImageFont.load_default(size=17))
    return canvas


if __name__ == "__main__":
    ASSETS.mkdir(exist_ok=True)
    for key, label, color in REACTIONS:
        frames = [frame(key, label, color, n) for n in range(12)]
        frames[0].save(ASSETS / (key + ".gif"), save_all=True, append_images=frames[1:], duration=100, loop=0, optimize=True)
