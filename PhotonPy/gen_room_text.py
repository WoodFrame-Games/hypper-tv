import sys
from PIL import Image

# usage: gen_room_text2.py <out.txt> [W] [H] [S] [C] [marker] [preview.png]
out = sys.argv[1]
W = int(sys.argv[2]) if len(sys.argv) > 2 else 77
H = int(sys.argv[3]) if len(sys.argv) > 3 else 10
S = int(sys.argv[4]) if len(sys.argv) > 4 else 3
C = int(sys.argv[5]) if len(sys.argv) > 5 else 171
marker = sys.argv[6] if len(sys.argv) > 6 else 'ZZY1'
preview = sys.argv[7] if len(sys.argv) > 7 else ''

src = Image.open(r'C:\Work\Hypper\hypper-tv\docs\textmesh-wall-154x60.png').convert('RGB')
crop = src.crop((0, 0, 154, 20))
rgb = crop.resize((W, H), Image.BOX)
mask = Image.new('L', crop.size)
px = crop.load(); mp = mask.load()
for y in range(crop.height):
    for x in range(crop.width):
        r, g, b = px[x, y]
        br = (r + g + b) / 3
        mp[x, y] = 255 if br > 100 else 0
m = mask.resize((W, H), Image.BOX)

WHITE = (255, 255, 255)
BLACK = (0, 0, 0)
ORANGE = (255, 170, 102)  # #FA6

grid = []
for y in range(H):
    row = []
    for x in range(W):
        cov = m.getpixel((x, y)) / 255.0
        r, g, b = rgb.getpixel((x, y))
        br = (r + g + b) / 3
        sat = max(r, g, b) - min(r, g, b)
        if cov < 0.35:
            col = WHITE
        elif br > 150 and sat < 60:
            col = BLACK
        elif r > g and g >= b and br > 90:
            col = ORANGE
        else:
            col = BLACK
        row.append(col)
    grid.append(row)

def hex3(rgbv):
    r, g, b = rgbv
    return f'{r//17:X}{g//17:X}{b//17:X}'

parts = [f'<size={S}%>']
runs = 0
for y in range(H):
    x = 0
    while x < W:
        c = grid[y][x]
        x2 = x + 1
        while x2 < W and grid[y][x2] == c:
            x2 += 1
        parts.append(f'<color=#{hex3(c)}>' + '█' * (x2 - x) + '</color>')
        runs += 1
        x = x2
    pad = C - W
    if pad > 0:
        parts.append('<color=#FFF>' + '█' * pad + '</color>')
        runs += 1
parts.append(f'<color=#FFF>{marker}</color></size>')
s = ''.join(parts)
open(out, 'w', encoding='utf-8').write(s)
print('chars', len(s), 'bytes', len(s.encode('utf-8')), 'runs', runs, 'W', W, 'H', H, 'S', S, 'C', C)

if preview:
    im = Image.new('RGB', (W, H))
    for y in range(H):
        for x in range(W):
            im.putpixel((x, y), grid[y][x])
    im.resize((W * 8, H * 8), Image.NEAREST).save(preview)
    print('preview', preview)
