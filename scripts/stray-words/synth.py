#!/usr/bin/env python3
"""Procedural non-speech clips: no recordings, no models. numpy + scipy only, fixed seeds.
Each clip: 2.5 s, 16 kHz mono PCM16, a faint mic noise floor (about -72 dBFS), the event in the middle.
Usage: synth.py <outdir>
Written for Mauna's stray-words check (see README.md beside it)."""
import sys, os, wave, numpy as np
from scipy.signal import butter, sosfilt, lfilter

R = 16000; N = int(2.5 * R)
def db(x): return 10 ** (x / 20)
def bp(x, lo, hi, o=4): return sosfilt(butter(o, [lo, hi], 'bandpass', fs=R, output='sos'), x)
def lp(x, f, o=2): return sosfilt(butter(o, f, 'lowpass', fs=R, output='sos'), x)
def hp(x, f, o=2): return sosfilt(butter(o, f, 'highpass', fs=R, output='sos'), x)
def pink(n, rng):  # an economy pink-noise filter on white noise
    w = rng.standard_normal(n)
    return lfilter([0.049922035, -0.095993537, 0.050612699, -0.004408786], [1, -2.494956002, 2.017265875, -0.522189400], w)
def reson(x, f, bw):  # two-pole resonator (formant)
    r = np.exp(-np.pi * bw / R); c = 2 * r * np.cos(2 * np.pi * f / R)
    return lfilter([1 - r], [1, -c, r * r], x)
def rms_to(x, d): return x * db(d) / (np.sqrt(np.mean(x[np.abs(x) > 1e-9] ** 2)) + 1e-12)
def place(ev, at):
    y = np.zeros(N); i = int(at * R); y[i:i + len(ev)] += ev[:N - i]; return y
def floor(rng):  # mic self-noise: pinkish, high-passed, about -72 dBFS RMS
    return rms_to(hp(pink(N, rng), 60), -72)
def env(n, a, d, shape=2.0):  # rise fraction a, fall fraction d, raised-cosine-ish
    t = np.linspace(0, 1, n); e = np.ones(n)
    e[t < a] = np.clip(np.sin(np.pi / 2 * t[t < a] / a), 0, 1) ** shape
    e[t > 1 - d] = np.clip(np.cos(np.pi / 2 * (t[t > 1 - d] - (1 - d)) / d), 0, 1) ** shape
    return e

def breath_in(rng):
    n = int(0.9 * R); x = rng.standard_normal(n)
    x = 0.6 * reson(x, 1300, 600) + 0.5 * reson(x, 2600, 900) + 0.25 * bp(x, 3500, 6000)
    x = hp(x, 250) * env(n, 0.75, 0.12, 1.5)
    return rms_to(x, -34)
def breath_out(rng):
    n = int(1.1 * R); x = rng.standard_normal(n)
    x = 0.8 * reson(x, 700, 500) + 0.5 * reson(x, 1600, 800) + 0.15 * bp(x, 2500, 5000)
    x = hp(x, 120) * env(n, 0.08, 0.8, 1.2)
    return rms_to(x, -33)
def sniff(rng):
    out = []
    for dur, lvl in ((0.14, -30), (0.20, -28)):
        n = int(dur * R); x = rng.standard_normal(n)
        x = 0.7 * reson(x, 3200, 1500) + 0.5 * bp(x, 4500, 7500) + 0.2 * reson(x, 1800, 700)
        out.append(rms_to(hp(x, 800) * env(n, 0.5, 0.3, 1.5), lvl))
        out.append(np.zeros(int(0.06 * R)))
    return np.concatenate(out)
def lip_smack(rng):
    n = int(0.12 * R); x = np.zeros(n)
    for t0, a in ((0.0, 1.0), (0.028, 0.45)):  # lips part: a pop, then a smaller wet release
        i = int(t0 * R); k = int(0.025 * R); tt = np.arange(k) / R
        burst = rng.standard_normal(k) * np.exp(-tt / 0.004)
        x[i:i + k] += a * (0.6 * reson(burst, 900, 400) + 0.4 * reson(burst, 2200, 900) + 0.3 * burst)
    tail = rng.standard_normal(n) * np.exp(-np.arange(n) / R / 0.03) * 0.05  # faint moist noise
    return rms_to(lp(hp(x + bp(tail, 2000, 6000), 150), 7000), -40)
def tongue_click(rng):
    n = int(0.08 * R); tt = np.arange(n) / R
    imp = np.zeros(n); imp[0] = 1.0; imp[1] = -0.6
    x = 0.8 * reson(imp, 2100, 250) + 0.6 * reson(imp, 3500, 400) + 0.3 * reson(imp, 1200, 300)
    x += 0.15 * rng.standard_normal(n) * np.exp(-tt / 0.003)
    x *= np.exp(-tt / 0.012)
    return rms_to(hp(x, 300), -39)
def cough(rng):
    # "khh-ah" burst: glottal pulse train at a falling pitch plus aspiration, vowel-shaped (about /a/).
    n = int(0.42 * R); tt = np.arange(n) / R
    f0 = 140 - 40 * tt / tt[-1]; ph = np.cumsum(f0 / R)
    pulses = (np.diff(np.floor(ph), prepend=0) > 0).astype(float)
    src = 0.5 * lfilter([1], [1, -0.97], pulses) + 0.9 * rng.standard_normal(n)
    x = reson(src, 650, 150) + 0.7 * reson(src, 1150, 200) + 0.4 * reson(src, 2700, 300) + 0.2 * bp(src, 3000, 6500)
    e = np.minimum(1, tt / 0.012) * np.exp(-tt / 0.11)
    first = rms_to(hp(x * e, 90), -27)
    # a second, smaller throat-clearing grunt
    n2 = int(0.3 * R); t2 = np.arange(n2) / R
    src2 = 0.6 * lfilter([1], [1, -0.97], (np.diff(np.floor(np.cumsum(np.full(n2, 105.0) / R)), prepend=0) > 0).astype(float)) + 0.4 * rng.standard_normal(n2)
    y = reson(src2, 450, 120) + 0.5 * reson(src2, 1000, 200)
    second = rms_to(hp(y * np.sin(np.pi * t2 / t2[-1]) ** 2, 80), -35)
    return np.concatenate([first, np.zeros(int(0.12 * R)), second])
def desk_tap(rng):
    def knock(a):
        n = int(0.15 * R); tt = np.arange(n) / R; x = np.zeros(n)
        for f, d, g in ((190, 0.035, 1.0), (430, 0.025, 0.7), (980, 0.012, 0.45), (2300, 0.006, 0.3), (4100, 0.003, 0.2)):
            x += g * np.sin(2 * np.pi * f * (1 + rng.uniform(-0.02, 0.02)) * tt) * np.exp(-tt / d)
        x += 0.3 * rng.standard_normal(n) * np.exp(-tt / 0.002)
        return a * x
    return rms_to(np.concatenate([knock(1.0), np.zeros(int(0.17 * R)), knock(0.8)]), -32)
def room_hiss(rng):
    n = int(1.5 * R); x = hp(pink(n, rng), 80) + 0.3 * hp(rng.standard_normal(n), 3000)
    x += 0.15 * lp(rng.standard_normal(n), 120)  # a little low rumble
    return rms_to(x * env(n, 0.15, 0.15, 1.0), -50)

def hum_at(f0):  # a steady voiced hum, a fan or a fridge: harmonics of f0
    def hum(rng):
        n = int(1.2 * R); tt = np.arange(n) / R
        x = sum(np.sin(2 * np.pi * f0 * k * tt + rng.uniform(0, 2 * np.pi)) / k for k in range(1, 8))
        return rms_to(x * env(n, 0.08, 0.17, 1.0), -31)
    return hum
def cough_close(rng):  # the cough with the microphone at the mouth: 24 dB louder
    return cough(rng) * db(24)

CLIPS = [("breath-in", breath_in, 11), ("breath-out", breath_out, 12), ("breath-sniff", sniff, 13),
         ("lip-smack", lip_smack, 21), ("tongue-click", tongue_click, 22), ("cough", cough, 31),
         ("desk-tap", desk_tap, 41), ("room-hiss", room_hiss, 51), ("hum", hum_at(160), 61),
         ("hum-low", hum_at(110), 62), ("hum-high", hum_at(220), 63), ("cough-close", cough_close, 31)]
out = sys.argv[1]
for name, fn, seed in CLIPS:
    rng = np.random.default_rng(seed); ev = fn(rng)
    at = (2.5 - len(ev) / R) / 2
    y = place(ev, at) + floor(rng)
    y = np.clip(y, -0.98, 0.98)
    with wave.open(os.path.join(out, name + ".wav"), "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(R); w.writeframes((y * 32767).astype("<i2").tobytes())
    print(f"{name:14s} seed={seed} event={len(ev)/R:.2f}s at={at:.2f}s peak={20*np.log10(np.abs(y).max()):.1f}dBFS")
