import sys
from PIL import Image

# usage: gen_room_image6.py <out.txt> <W> <H> <size_percent> <cols_per_row> [marker] [char]
out = sys.argv[1]
W = int(sys.argv[2])
H = int(sys.argv[3])
S = int(sys.argv[4])
C = int(sys.argv[5])
marker = sys.argv[6] if len(sys.argv) > 6 else 'ZZIMG'
ch = sys.argv[7] if len(sys.argv) > 7 else '█'

im = Image.open(r'C:\Work\Hypper\hypper-tv\docs\textmesh-wall-154x60.png').convert('RGB')
im = im.resize((W, H), Image.NEAREST)

def hex3(rgb):
    r, g, b = rgb
    return f'{r//17:X}{g//17:X}{b//17:X}'

def map_color(rgb):
    r, g, b = rgb
    br = (r + g + b) / 3
    if br < 80:
        return (255, 255, 255)  # dark background -> white (invisible on item bg)
    if r > 200 and g > 200 and b > 200:
        return (0, 0, 0)  # white foreground -> black for contrast
    if br > 180:
        return (r * 2 // 3, g * 2 // 3, b * 2 // 3)
    return (r, g, b)

parts = [f'<size={S}%>']
runs = 0
for y in range(H):
    row = [map_color(im.getpixel((x, y))) for x in range(W)]
    x = 0
    while x < W:
        c = row[x]
        x2 = x + 1
        while x2 < W and row[x2] == c:
            x2 += 1
        parts.append(f'<color=#{hex3(c)}>' + ch * (x2 - x) + '</color>')
        runs += 1
        x = x2
    pad = C - W
    if pad > 0:
        parts.append('<color=#FFF>' + ch * pad + '</color>')
        runs += 1
parts.append(f'<color=#FFF>{marker}</color></size>')
s = ''.join(parts)
open(out, 'w', encoding='utf-8').write(s)
print('chars', len(s), 'bytes', len(s.encode('utf-8')), 'runs', runs, 'W', W, 'H', H, 'S', S, 'C', C)
