# Stray-words check

Whisper writes a word or two (`You`, `Thank you.`) for some sounds that aren't speech, and Mauna sends such a final
empty ([compatibility](../../docs/compatibility.md), "Words with no speech behind them"). This check runs the rule
against a real model:

```
node scripts/stray-words/check.mjs ws://127.0.0.1:54155 whisper-large-v3-turbo
```

It needs a running Mauna with the Whisper model and Kokoro loaded, and Node 22 or later. It streams each clip below
into `/v1/listen` in real time, as a voice agent does, and checks that no final has words in it. Then it has Kokoro say
short answers (`Yes.`, `No.`, `Okay.`, `Sure.`, `Hi.`) in two voices and checks that each is heard. It also prints
what the model wrote for each clip with `stray_words=keep`. It exits 1 if a check fails. `--noise a.wav` adds a 16 kHz
mono PCM16 clip of your own that must give no words, and `--speech b.wav` one that must give exactly one final with
words; keep such clips out of the repository.

## The clips

`clips/` holds sounds a microphone picks up between words: breaths in and out, a sniff, a lip smack, a tongue click,
a cough, two taps on a desk, room hiss, and a steady hum at three pitches, as a fan or a fridge makes. All are 2.5 s,
16 kHz mono PCM16, with a faint noise floor (about -72 dBFS) and the sound in the middle, at about the level a headset
microphone records them; `cough-close` is the cough again with the microphone at the mouth, 24 dB louder. At these
levels the stream's voice detector drops most of them; the hums and the close cough reach the model, which writes words
for them ("Thank you.", "and", "*Gunshot*"), and those are the finals the rule sends empty.

They are generated, not recorded: `synth.py` makes them from filtered noise, resonators and pulse trains with fixed
seeds, so they are the same on every run. No voice or recording goes into them. To make them again:

```
uv run --with numpy --with scipy python scripts/stray-words/synth.py scripts/stray-words/clips
```
