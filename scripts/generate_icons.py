#!/usr/bin/env python3
"""Render icon.svg faithfully, including clipping and use references.

Requires CairoSVG and Pillow: python -m pip install cairosvg pillow
Run from any directory: python scripts/generate_icons.py
"""
from pathlib import Path
import cairosvg

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / 'app/src/main/res'
source = (ROOT / 'icon.svg').read_text()
# Rasterize the supplied vector with a full SVG renderer; Android vectors do not
# support this artwork's SVG use references and clipping directly.
for density, size in [('mdpi', 108), ('hdpi', 162), ('xhdpi', 216), ('xxhdpi', 324), ('xxxhdpi', 432)]:
    target = RES / f'drawable-{density}'
    target.mkdir(exist_ok=True)
    cairosvg.svg2png(bytestring=source.encode(), write_to=str(target / 'ic_brand.png'),
                    output_width=size, output_height=size)

# Trace the original artwork's alpha mask into one white compound path. Its
# transparent gaps remain transparent; no hand-drawn replacement is involved.
from io import BytesIO
import xml.etree.ElementTree as ET
from PIL import Image

size = 512
png = cairosvg.svg2png(bytestring=source.encode(), output_width=size, output_height=size)
alpha = Image.open(BytesIO(png)).convert('RGBA').getchannel('A')
mask = alpha.point(lambda value: 255 if value >= 128 else 0)
pixels = mask.load()
edges = {}


def opaque(x, y):
    return 0 <= x < size and 0 <= y < size and pixels[x, y] != 0


def edge(start, end):
    edges.setdefault(start, []).append(end)


for y in range(size):
    for x in range(size):
        if not opaque(x, y):
            continue
        if not opaque(x, y - 1):
            edge((x, y), (x + 1, y))
        if not opaque(x + 1, y):
            edge((x + 1, y), (x + 1, y + 1))
        if not opaque(x, y + 1):
            edge((x + 1, y + 1), (x, y + 1))
        if not opaque(x - 1, y):
            edge((x, y + 1), (x, y))


def simplify(points, tolerance=0.65):
    if len(points) <= 2:
        return points
    ax, ay = points[0]
    bx, by = points[-1]
    dx, dy = bx - ax, by - ay
    length = (dx * dx + dy * dy) ** 0.5
    if length == 0:
        middle = len(points) // 2
        return simplify(points[:middle + 1])[:-1] + simplify(points[middle:])
    distances = [abs(dy * (x - ax) - dx * (y - ay)) / length for x, y in points]
    index = max(range(len(points)), key=distances.__getitem__)
    if distances[index] <= tolerance:
        return [points[0], points[-1]]
    return simplify(points[:index + 1])[:-1] + simplify(points[index:])


paths = []
while edges:
    start = next(iter(edges))
    points = [start]
    current = start
    while True:
        next_point = edges[current].pop()
        if not edges[current]:
            del edges[current]
        points.append(next_point)
        current = next_point
        if current == start:
            break
    points = simplify(points)
    if len(points) >= 4:
        paths.append('M' + ' L'.join(f'{x},{y}' for x, y in points[:-1]) + ' Z')

android = 'http://schemas.android.com/apk/res/android'
ET.register_namespace('android', android)
vector = ET.Element('vector', {
    f'{{{android}}}width': '24dp', f'{{{android}}}height': '24dp',
    f'{{{android}}}viewportWidth': str(size), f'{{{android}}}viewportHeight': str(size),
})
ET.SubElement(vector, 'path', {
    f'{{{android}}}fillColor': '#FFFFFFFF', f'{{{android}}}fillType': 'evenOdd',
    f'{{{android}}}pathData': ' '.join(paths),
})
ET.indent(vector)
(RES / 'drawable/ic_status.xml').write_text(ET.tostring(vector, encoding='unicode') + '\n')
