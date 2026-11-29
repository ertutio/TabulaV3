import csv
from collections import deque
import math
from pathlib import Path
import sys

from PIL import Image


def linear(channel):
    value = channel / 255
    return value / 12.92 if value <= 0.04045 else ((value + 0.055) / 1.055) ** 2.4


def luminance(pixel):
    return sum(weight * linear(channel) for weight, channel in zip((0.2126, 0.7152, 0.0722), pixel))


def ratio(first, second):
    low, high = sorted((luminance(first), luminance(second)))
    return (high + 0.05) / (low + 0.05)


def read(stage, tone):
    return Image.open(root / stage / f"{tone}.png").convert("RGB")


root = Path(sys.argv[1])
before, after = (read(stage, "a-bright") for stage in ("before", "after"))
assert before.size == after.size == (900, 2000)
controls = {"close": (630, 81, 738, 189), "share": (765, 81, 873, 189)}
directions = ((0, 1), (1, 0), (0, -1), (-1, 0))


def exterior_of_glyph(image, box):
    left, top, right, bottom = box
    outer = {(left, top)}
    queue = deque(outer)
    while queue:
        x, y = queue.popleft()
        for dx, dy in directions:
            point = (x + dx, y + dy)
            if (
                left <= point[0] < right and top <= point[1] < bottom
                and point not in outer and min(image.getpixel(point)) < 220
            ):
                outer.add(point)
                queue.append(point)
    return outer


with (root / "contrast-pixels.csv").open("w", encoding="utf-8", newline="") as output:
    writer = csv.writer(output)
    writer.writerow((
        "control", "white_px", "adjacent_px", "glass_px",
        "before_white_rgb", "before_adjacent_rgb",
        "after_white_rgb", "after_outline_rgb", "after_glass_rgb",
        "before_ratio", "after_fill_to_outline", "after_outline_to_glass_reference",
    ))
    for control, (left, top, right, bottom) in controls.items():
        scores = []
        exterior = exterior_of_glyph(before, (left, top, right, bottom))
        for x in range(left + 18, right - 18):
            for y in range(top + 18, bottom - 18):
                p = (x, y)
                white = before.getpixel(p)
                if min(white) < 250:
                    continue
                for dx, dy in directions:
                    # Use the same points in both renders. At this density, two pixels outside
                    # a solid white edge clear the old glyph AA and fall within the new outline.
                    adjacent = (x + 2 * dx, y + 2 * dy)
                    glass = (x + 6 * dx, y + 6 * dy)
                    old_adjacent, old_glass = (before.getpixel(point) for point in (adjacent, glass))
                    if not (
                        adjacent in exterior and glass in exterior
                        and 0.38 <= luminance(old_adjacent) <= 0.78
                        and all(abs(a - b) <= 18 for a, b in zip(old_adjacent, old_glass))
                        and min(before.getpixel((x - dx, y - dy))) >= 250
                    ):
                        continue
                    new_white, new_outline, new_glass = (after.getpixel(point) for point in (p, adjacent, glass))
                    values = (
                        ratio(white, old_adjacent),
                        ratio(new_white, new_outline),
                        ratio(new_outline, old_adjacent),
                    )
                    writer.writerow((control, p, adjacent, glass, white, old_adjacent,
                                     new_white, new_outline, new_glass, *(round(v, 4) for v in values)))
                    scores.append(values)
        assert scores, f"No probes for {control}"
        print(control, len(scores))
        for name, values in zip(("before", "fill/outline", "outline/original glass"), zip(*scores)):
            ordered = sorted(values)
            print(f"  {name}: min {ordered[0]:.2f}, p05 {ordered[math.floor(len(ordered)*0.05)]:.2f}, max {ordered[-1]:.2f}")
        assert min(v[1] for v in scores) >= 3, f"{control} fill/outline failed 3:1"

for stage in ("before", "after"):
    for tone in ("a-bright", "b-dark"):
        picture = read(stage, tone)
        for name, box in controls.items():
            picture.crop(box).save(root / stage / f"{tone}-{name}.png")
