#!/usr/bin/env python3
"""Generate a USSR flag room name for Hypper 0.5.1.1 (legacy UI Text rich text).

Pixel cell: <size=2%><b> -> 1x3 px solid blocks, 343 columns per wrapped line,
14 rows fit into the 43 px ServerName rect. Rows are padded to 343 px with white
'M' (2 px) and '#' (1 px) glyphs; block padding would cost 3 bytes per pixel.
"""
import os
import sys
from PIL import Image

OUT_DEFAULT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'docs', 'room-flag-name.txt')
PREVIEW_DEFAULT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'docs', 'room-flag-preview.png')

W, H = 96, 14
C = 343          # wrap width in 1 px columns at <size=2%><b>
IX, IY = 5, 0    # icon offset

RED = '#F00'
GOLD = '#FD0'
WHITE = '#FFF'

# 24x14 hammer & sickle + star, rows of inclusive (x0, x1) spans in icon coords.
ICON = [
    [(15, 15)],
    [(14, 16)],
    [(10, 20)],
    [(11, 19)],
    [(12, 13), (17, 18)],
    [(11, 12), (18, 19)],
    [],
    [(3, 8), (20, 22)],
    [(1, 6), (7, 8), (22, 25)],
    [(8, 9), (24, 27)],
    [(9, 10), (26, 29)],
    [(10, 11), (27, 30)],
    [(11, 12), (25, 31)],
    [(12, 13), (20, 26), (4, 19)],
]

RGB = {RED: (255, 0, 0), GOLD: (255, 205, 0), WHITE: (255, 255, 255)}


def build_grid():
    grid = [[RED for _ in range(W)] for _ in range(H)]
    for y, spans in enumerate(ICON):
        for x0, x1 in spans:
            for x in range(x0, x1 + 1):
                gx, gy = IX + x, IY + y
                if 0 <= gx < W and 0 <= gy < H:
                    grid[gy][gx] = GOLD
    return grid


def pad_chars(px):
    # 'M' advances 2 px at <size=2%><b>, '#' advances 1 px; both are 1 UTF-8 byte.
    return 'M' * (px // 2) + ('#' * (px % 2))


def build_room_name(grid):
    parts = ['<size=2%><b>']
    for row in grid:
        x = 0
        while x < W:
            col = row[x]
            x2 = x + 1
            while x2 < W and row[x2] == col:
                x2 += 1
            parts.append(f'<color={col}>' + '█' * (x2 - x) + '</color>')
            x = x2
        parts.append(f'<color={WHITE}>' + pad_chars(C - W) + '</color>')
    parts.append('<color=#FFF>ZFLG</color></b></size>')
    return ''.join(parts)


def save_preview(grid, path):
    im = Image.new('RGB', (W, H * 3), (255, 255, 255))
    for gy, row in enumerate(grid):
        for gx, col in enumerate(row):
            for dy in range(3):
                im.putpixel((gx, gy * 3 + dy), RGB[col])
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    im.resize((W * 6, H * 3 * 6), Image.NEAREST).save(path)


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else OUT_DEFAULT
    preview = sys.argv[2] if len(sys.argv) > 2 else PREVIEW_DEFAULT
    grid = build_grid()
    name = build_room_name(grid)
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    with open(out, 'w', encoding='utf-8', newline='') as f:
        f.write(name)
    save_preview(grid, preview)
    print(f'chars={len(name)} bytes={len(name.encode("utf-8"))} grid={W}x{H} cell=1x3px wrap={C} marker=ZFLG')
    print(f'name={os.path.abspath(out)}')
    print(f'preview={os.path.abspath(preview)}')


if __name__ == '__main__':
    main()
