#!/usr/bin/env python3
"""Build the 96x42 px USSR flag room name from the real flag image.

Display pipeline on Hypper 0.5.1.1:
  <size=1%><b> and glyph 'M' -> 1x2 px colored pixel (21 rows = 42 px),
  343 cells per wrapped line. Rows are 96 colored cells + 247 white 'M'
  padding (343 chars total, 1 byte each); block '█' would cost 3 bytes.
  Markup restores the real flag emblem cropped from the source image.
"""
import os
import sys
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
DOCS = os.path.normpath(os.path.join(HERE, '..', 'docs'))
SOURCE_DEFAULT = os.path.join(DOCS, 'flag-ussr-source.png')
OUT_DEFAULT = os.path.join(DOCS, 'room-flag-name.txt')
PREVIEW_DEFAULT = os.path.join(DOCS, 'room-flag-preview.png')
PLAIN_DEFAULT = os.path.join(DOCS, 'room-flag-96x42.png')

W, H = 96, 21           # 96x42 px, cell = 1x2 px
C = 343                 # wrap width in cells at <size=1%><b>
EMBLEM_CROP = (121, 35, 279, 268)
IW, IH = 20, 16         # emblem grid, physical 20x32 px
IX, IY = 5, 1
THRESH = 0.28
MARKER = 'ZFLG'

RED = '#F00'
GOLD = '#FD0'
WHITE = '#FFF'
RGB = {RED: (255, 0, 0), GOLD: (255, 205, 0), WHITE: (255, 255, 255)}


def build_grid(src):
    crop = src.crop(EMBLEM_CROP)
    mask = Image.new('L', crop.size)
    px = crop.load()
    mp = mask.load()
    for y in range(crop.height):
        for x in range(crop.width):
            r, g, b = px[x, y]
            mp[x, y] = 255 if (g > 90 and r > 140) else 0
    small = mask.resize((IW, IH), Image.BOX)
    grid = [[RED for _ in range(W)] for _ in range(H)]
    for y in range(IH):
        for x in range(IW):
            if small.getpixel((x, y)) / 255.0 >= THRESH:
                gx, gy = IX + x, IY + y
                if 0 <= gx < W and 0 <= gy < H:
                    grid[gy][gx] = GOLD
    return grid


def build_room_name(grid):
    parts = ['<size=1%><b>']
    for row in grid:
        x = 0
        while x < W:
            col = row[x]
            x2 = x + 1
            while x2 < W and row[x2] == col:
                x2 += 1
            parts.append(f'<color={col}>' + 'M' * (x2 - x) + '</color>')
            x = x2
        parts.append(f'<color={WHITE}>' + 'M' * (C - W) + '</color>')
    parts.append(f'<color=#FFF>{MARKER}</color></b></size>')
    return ''.join(parts)


def save_previews(grid, preview_path, plain_path):
    im = Image.new('RGB', (W, H * 2), (255, 255, 255))
    for gy, row in enumerate(grid):
        for gx, col in enumerate(row):
            im.putpixel((gx, gy * 2), RGB[col])
            im.putpixel((gx, gy * 2 + 1), RGB[col])
    os.makedirs(os.path.dirname(os.path.abspath(plain_path)), exist_ok=True)
    im.save(plain_path)
    im.resize((W * 6, H * 2 * 6), Image.NEAREST).save(preview_path)


def main():
    src_path = sys.argv[1] if len(sys.argv) > 1 else SOURCE_DEFAULT
    out = sys.argv[2] if len(sys.argv) > 2 else OUT_DEFAULT
    preview = sys.argv[3] if len(sys.argv) > 3 else PREVIEW_DEFAULT
    plain = sys.argv[4] if len(sys.argv) > 4 else PLAIN_DEFAULT
    src = Image.open(src_path).convert('RGB')
    grid = build_grid(src)
    name = build_room_name(grid)
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    with open(out, 'w', encoding='utf-8', newline='') as f:
        f.write(name)
    save_previews(grid, preview, plain)
    print(f'chars={len(name)} bytes={len(name.encode("utf-8"))} grid={W}x{H*2}px cell=1x2px wrap={C} marker={MARKER}')
    print(f'name={os.path.abspath(out)}')
    print(f'preview={os.path.abspath(preview)}')
    print(f'plain={os.path.abspath(plain)}')


if __name__ == '__main__':
    main()
