"""Mauna's hero: dusk over layered mountain ridges, drawn as SVG from a fixed seed.

Our own composition, no source images: run `python3 make-hero.py > hero.svg`, then render hero.svg to a
2400x1350 JPEG (render.sh). Far ridges are pale and warm with the light behind them; near ones dark and cool.
"""
import math
import random

W, H = 2400, 1350
rng = random.Random(4207)


def ridge(base, amp, rough, peaks):
    """A ridge line: a few broad peaks plus finer noise, midpoint-displaced so it reads as rock, not waves."""
    n = 2 ** 8
    ys = [0.0] * (n + 1)
    step, scale = n, rough
    ys[0], ys[n] = rng.uniform(-1, 1), rng.uniform(-1, 1)
    while step > 1:
        half = step // 2
        for i in range(half, n, step):
            ys[i] = (ys[i - half] + ys[i + half]) / 2 + rng.uniform(-scale, scale)
        step, scale = half, scale * 0.62
    pts = []
    for i, y in enumerate(ys):
        x = W * i / n
        lift = sum(h * max(0.0, 1 - abs(x - px) / wd) ** 1.15 for px, h, wd in peaks)
        pts.append((x, base - lift - amp * y))
    return pts


def path(pts):
    d = f"M0 {H} L" + " L".join(f"{x:.1f} {y:.1f}" for x, y in pts) + f" L{W} {H} Z"
    return d


layers = [
    # base y, roughness amp, roughness, broad peaks (x, height, width), fill top, fill bottom
    (790, 75, 1.0, [(700, 300, 420), (1500, 200, 380), (2050, 170, 300)], "#7a6f86", "#5e5a72"),
    (880, 85, 1.0, [(380, 220, 330), (1180, 380, 300), (1900, 240, 340)], "#4f5468", "#3d4356"),
    (990, 80, 1.0, [(150, 160, 330), (900, 250, 360), (1650, 300, 280), (2300, 190, 280)], "#333c4b", "#2a313d"),
    (1120, 95, 1.0, [(600, 210, 420), (1400, 140, 340), (2100, 250, 380)], "#222a33", "#1b2128"),
    (1260, 105, 1.0, [(250, 170, 380), (1250, 100, 460), (2250, 200, 340)], "#151b21", "#11161b"),
]

out = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="{W}" height="{H}">', "<defs>",
       '<linearGradient id="sky" x1="0" y1="0" x2="0" y2="1">'
       '<stop offset="0" stop-color="#1b2433"/><stop offset=".38" stop-color="#3b4658"/>'
       '<stop offset=".5" stop-color="#8a6a62"/><stop offset=".6" stop-color="#d88a4a"/>'
       '<stop offset=".72" stop-color="#f0b06a"/></linearGradient>',
       '<radialGradient id="glow" cx=".62" cy=".56" r=".5"><stop offset="0" stop-color="#ffb46a" stop-opacity=".7"/>'
       '<stop offset="1" stop-color="#ffc27a" stop-opacity="0"/></radialGradient>',
       '<linearGradient id="haze" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#e9a46a" stop-opacity="0"/>'
       '<stop offset="1" stop-color="#e9a46a" stop-opacity=".18"/></linearGradient>']
for i, (*_, top, bottom) in enumerate(layers):
    out.append(f'<linearGradient id="r{i}" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="{top}"/>'
               f'<stop offset="1" stop-color="{bottom}"/></linearGradient>')
out.append("</defs>")
out.append(f'<rect width="{W}" height="{H}" fill="url(#sky)"/>')
out.append(f'<rect width="{W}" height="{H}" fill="url(#glow)"/>')
# A few early stars in the upper sky only.
for _ in range(70):
    x, y = rng.uniform(0, W), rng.uniform(0, H * 0.3)
    out.append(f'<circle cx="{x:.0f}" cy="{y:.0f}" r="{rng.uniform(.8, 1.8):.1f}" fill="#fff" '
               f'opacity="{rng.uniform(.15, .55) * (1 - y / (H * .3)):.2f}"/>')
for i, (base, amp, rough, peaks, *_ ) in enumerate(layers):
    pts = ridge(base, amp, rough, peaks)
    out.append(f'<path d="{path(pts)}" fill="url(#r{i})"/>')
    if i < 3:  # the light behind catches the far crests
        line = " L".join(f"{x:.1f} {y:.1f}" for x, y in pts)
        out.append(f'<path d="M{line}" fill="none" stroke="#f3b778" stroke-opacity="{.35 - i * .1:.2f}" stroke-width="2"/>')
        out.append(f'<path d="{path(pts)}" fill="url(#haze)"/>')
out.append("</svg>")
print("\n".join(out))
