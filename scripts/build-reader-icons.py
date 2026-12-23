"""Writes every app icon from the drawings; nothing is redrawn here.

  logo.svg                   the icon: Android, and the extension at 128 px
  docs/brand/icon-*.svg      the same icon drawn for 48, 32 and 16 px

Run it from anywhere after changing a drawing: python3 scripts/build-reader-icons.py
Needs Pillow.
"""
from pathlib import Path
import re
import xml.etree.ElementTree as ET
from PIL import Image, ImageChops, ImageDraw

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / 'android/app/src/main/res'
SVG = '{http://www.w3.org/2000/svg}'
GRID = 1024


def read(path):
    """The three layers of a drawing: ground, light and book."""
    svg = ET.parse(path).getroot()
    gradients = {
        g.attrib['id']: (float(g.attrib['y1']), float(g.attrib['y2']),
                         [(float(s.attrib['offset']), s.attrib['stop-color']) for s in g])
        for g in svg.iter(SVG + 'linearGradient')}
    paths = {p.attrib['id']: p.attrib for p in svg.iter(SVG + 'path')}
    return {
        'radius': float(svg.find(SVG + 'rect').attrib['rx']),
        'ground': gradients['ground'],
        'light': gradients['light'],
        'keyhole': paths['keyhole-light']['d'],
        'book': paths['book']['d'],
        'cream': paths['book']['fill'],
    }


def outlines(d, steps=24):
    """Absolute M L H V Q C Z path data as polygons."""
    tokens = re.findall(r'[A-Za-z]|-?\d*\.?\d+', d)
    shapes, points, i, x, y, command = [], [], 0, 0.0, 0.0, ''
    count = {'M': 2, 'L': 2, 'H': 1, 'V': 1, 'Q': 4, 'C': 6}
    while i < len(tokens):
        if tokens[i].isalpha():
            command = tokens[i]
            i += 1
        if command == 'Z':
            shapes.append(points)
            points = []
            continue
        if command not in count:
            raise ValueError(f'unsupported path command {command}')
        v = list(map(float, tokens[i:i + count[command]]))
        i += count[command]
        if command in 'ML':
            curve = [(v[0], v[1])]
        elif command == 'H':
            curve = [(v[0], y)]
        elif command == 'V':
            curve = [(x, v[0])]
        else:
            p = [(x, y), *zip(v[::2], v[1::2])]
            curve = [bezier(p, n / steps) for n in range(1, steps + 1)]
        points += curve
        x, y = points[-1]
    return shapes


def bezier(p, t):
    while len(p) > 1:
        p = [((1 - t) * a[0] + t * b[0], (1 - t) * a[1] + t * b[1]) for a, b in zip(p, p[1:])]
    return p[0]


def fade(gradient, size):
    """A gradient that runs down the whole grid, as an image."""
    y1, y2, stops = gradient
    column = Image.new('RGB', (1, size))
    for row in range(size):
        t = ((row + .5) * GRID / size - y1) / (y2 - y1)
        t = min(max(t, stops[0][0]), stops[-1][0])
        (o1, c1), (o2, c2) = next(s for s in zip(stops, stops[1:]) if t <= s[1][0])
        k = (t - o1) / (o2 - o1)
        a, b = (tuple(int(c[n:n + 2], 16) for n in (1, 3, 5)) for c in (c1, c2))
        column.putpixel((0, row), tuple(round(m + (n - m) * k) for m, n in zip(a, b)))
    return column.resize((size, size))


def render(drawing, size, round_corners=True, scale=1.0):
    big = size * max(8, -(-1024 // size))
    k = big / GRID

    def mask(d):
        # Holes are separate outlines inside another one, so each outline flips what it covers.
        m = Image.new('1', (big, big))
        for shape in outlines(d):
            one = Image.new('1', (big, big))
            ImageDraw.Draw(one).polygon(
                [((512 + (x - 512) * scale) * k, (512 + (y - 512) * scale) * k) for x, y in shape], fill=1)
            m = ImageChops.logical_xor(m, one)
        return m

    im = fade(drawing['ground'], big)
    im.paste(fade(drawing['light'], big), mask=mask(drawing['keyhole']))
    im.paste(Image.new('RGB', (big, big), drawing['cream']), mask=mask(drawing['book']))
    tile = Image.new('L', (big, big), 0 if round_corners else 255)
    if round_corners:
        ImageDraw.Draw(tile).rounded_rectangle((0, 0, big - 1, big - 1), drawing['radius'] * k, fill=255)
    im.putalpha(tile)
    # Pillow weighs the colours by their opacity here, so the corners stay clean.
    return im.resize((size, size), Image.Resampling.BOX)


# Android shows the middle 72 of 108 dp and may cut it to a circle, so the book
# is drawn at 86 % of its size in the tile. That keeps it inside every mask.
IN_MASK = .86
VIEWPORT = round(108 * GRID / 72 / IN_MASK)


def vector(name, body, viewport=VIEWPORT, gradients=False):
    aapt = ' xmlns:aapt="http://schemas.android.com/aapt"' if gradients else ''
    (RES / f'drawable/{name}.xml').write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<!-- Written by scripts/build-reader-icons.py from logo.svg. -->\n'
        f'<vector xmlns:android="http://schemas.android.com/apk/res/android"{aapt} android:width="108dp" android:height="108dp" '
        f'android:viewportWidth="{viewport}" android:viewportHeight="{viewport}">\n{body}</vector>\n')


def gradient_path(d, y1, y2, stops, pad):
    items = ''.join(f'{pad}      <item android:offset="{o:g}" android:color="{c}" />\n' for o, c in stops)
    return (f'{pad}<path android:pathData="{d}">\n{pad}  <aapt:attr name="android:fillColor">\n'
            f'{pad}    <gradient android:type="linear" android:startX="0" android:startY="{y1:g}" android:endX="0" android:endY="{y2:g}">\n'
            f'{items}{pad}    </gradient>\n{pad}  </aapt:attr>\n{pad}</path>\n')


def android(drawing):
    shift = (VIEWPORT - GRID) // 2
    group = f'  <group android:translateX="{shift}" android:translateY="{shift}">\n%s  </group>\n'
    book = '    <path android:fillColor="{}" android:pathData="{}" />\n'
    vector('ic_reader', group % (gradient_path(drawing['keyhole'], *drawing['light'], '    ')
                                 + book.format(drawing['cream'], drawing['book'])), gradients=True)
    vector('ic_reader_monochrome', group % book.format('#FFFFFF', drawing['book']))
    y1, y2, stops = drawing['ground']
    vector('ic_reader_background', gradient_path('M0,0h108v108h-108z', 18 + 72 * y1 / GRID, 18 + 72 * y2 / GRID, stops, '  '),
           viewport=108, gradients=True)
    for density, size in [('mdpi', 48), ('hdpi', 72), ('xhdpi', 96), ('xxhdpi', 144), ('xxxhdpi', 192)]:
        render(drawing, size, scale=IN_MASK).save(RES / f'mipmap-{density}/ic_launcher.png')


if __name__ == '__main__':
    logo = read(ROOT / 'logo.svg')
    android(logo)
    render(logo, 128).save(ROOT / 'chrome/icons/icon128.png')
    for size in (48, 32, 16):
        render(read(ROOT / f'docs/brand/icon-{size}.svg'), size).save(ROOT / f'chrome/icons/icon{size}.png')
