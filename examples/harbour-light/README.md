# The Harbour Light

A phone-sized voice demo: you ring the front desk of a small hotel, The Harbour Light, and book a room by talking.
Everything runs on this computer: Mauna hears you and speaks the reply, a small chat model on Fornax4j answers, and
a booking card fills in as you go, with a running total. It is also a sample client for Mauna: the microphone and
the voice go through Deepgram's own JavaScript SDK (`@deepgram/sdk`), pointed at Mauna.

The rooms are plain and believable: the Garden Room at $210 a night and the Harbour View Room at $280. The
receptionist gives names and prices, nothing more, and always ends her list with the Presidential Suite, at $4,800 a
night, as a joke she expects you to turn down. Take it, and add the limousine, the champagne and the rose petals, and
watch the total climb.

**[Watch the demo](https://liberation-data.com/mauna/)**

<img src="docs/confirmed.png" width="390" alt="The Harbour Light at phone size: the booking card, Confirmed, with the Presidential Suite for two nights, the limousine pickup, champagne and rose petals, $11,830 in all, above the end of the conversation">

It is built on [Desk](https://www.npmjs.com/package/@liberation-data/desk)'s phone layout: one window filling the
screen.

## What it shows

- **Tap to talk, tap to cut in.** Tap Talk and speak; a pause ends your turn (Mauna's endpointing), or tap Finish.
  While she speaks, tap Cut in: she stops at once, and the app keeps what you heard. "I'll take it!", said over her
  offer of the suite, takes the suite.
- **Streaming all the way.** Each sentence of the reply is sent to be spoken as soon as it is written, so she starts
  talking while the model is still writing the rest.
- **Structured state, not prose.** The card is driven by JSON the model writes after each of your turns, held to a
  JSON schema, checked against the catalogue, with the dates and totals worked out by the app.
- **Every model named on screen**, at the foot of the window.

## The models

| Does | Model | Asked for as |
|---|---|---|
| Hears you | Whisper large-v3-turbo (q5_0, whisper.cpp) | `whisper-large-v3-turbo` |
| Answers, and keeps the card | Qwen3 4B Instruct 2507 (Q4_K_M) | `qwen3-4b` |
| Speaks | Kokoro 82M, voice `af_heart`, at 1.15 times its pace | `kokoro-af_heart` |

Qwen3 4B was the smallest model tried that kept to the demo's script: 10 runs in 10 with `npm run rehearse`. Qwen3
0.6B and Qwen2.5 1.5B didn't keep to it, and Ministral 3 3B kept to it 4 runs in 5.

The chat model has one tool, `look_up_catalogue`, which gives the rooms and add-ons with their prices. Until the
conversation has looked it up, the app requires the model to call it before replying, so no price is made up.

## Run it

You need JDK 25 (to build Mauna), the `fornax` command (Fornax4j 0.4.0 or later), Node 22.18 or later, and the three
models in the Hugging Face cache (`fornax pull whisper-large-v3-turbo`, `fornax pull qwen3-4b`, `fornax pull kokoro`).

**1. Build Mauna's plugin** from this checkout, at the repository's root. The app names its voice by Mauna's own id
(`kokoro-af_heart`), which takes Mauna after 0.2.0:

```sh
./gradlew pluginJar     # build/libs/mauna-<version>-fornax-plugin.jar
```

**2. Start a Fornax4j server** with the three models and Mauna as its plugin. Put the jar in a folder of its own with
a plugins file, `plugins.properties` (the file and its folder must be yours, and written by no one else):

```properties
plugin.mauna.jar = mauna-0.2.0-fornax-plugin.jar
plugin.mauna.sha256 = <the jar's SHA-256, from sha256sum>
plugin.mauna.listen = 127.0.0.1:54155
plugin.mauna.MAUNA_LISTEN_MODEL = whisper-large-v3-turbo
plugin.mauna.MAUNA_SPEAK_MODEL = kokoro
plugin.mauna.MAUNA_SPEAK_VOICE = af_heart
```

```sh
fornax server -m qwen3-4b -m whisper-large-v3-turbo -m kokoro \
  --plugins path/to/plugins.properties --cors http://localhost:5173
```

The chat API is then at `http://localhost:54154` and Mauna at `http://localhost:54155`. `--cors` lets the app's page
call both: Mauna allows the server's origins.

**3. Start the app**, in this folder:

```sh
npm install
npm run dev             # http://localhost:5173
```

Open it at phone size (a browser's device mode) and allow the microphone. The dev server listens on localhost
only, which is also what lets the page use the microphone; a phone would need HTTPS and the servers' URLs set.
`VITE_MAUNA_URL`, `VITE_FORNAX_URL`, `VITE_LISTEN_MODEL`, `VITE_CHAT_MODEL`, `VITE_VOICE`, `VITE_SPEED` (the
voice's pace: Mauna's speak `speed`, 0.7 to 1.5, 1.15 by default) and `VITE_ENDPOINTING` (the pause that ends a
turn, 500 ms by default) change the defaults; see `src/config.ts`. A Mauna
with keys wants `VITE_MAUNA_KEY`, best a short-lived token from `/v1/auth/grant`.

## How fast it is

From the end of the guest's speech to the first sound of the reply: **1.4 to 2.3 s**, over two dry runs of the
script (10 turns), median 2.1 s. The first turn is the slowest, as it looks the catalogue up first; the shortest
replies ("I'll take it!", "Book it.") are the quickest. Measured by the dry run below, from the end of each line's
audio to the moment the reply's first audio played, on an AMD Ryzen AI Max+ 395 laptop (Radeon 8060S, Vulkan), with
nothing else on the GPU and other work on the CPU (load average about 6 on 32 threads). Of that time, about 0.5 s is
the pause that ends the turn.

Her pace is Kokoro's own speed setting, which Mauna's speak takes as `speed` and Fornax4j passes to the model, so
her pitch is untouched. Kokoro shortens speech by less than the factor asked: at 1.15 a reply takes 7 to 9%
less time, at 1.3 about 16% less.

## Tests and checks

```sh
npm test                # the catalogue, the card and its totals, how replies and cut-ins are sequenced
npm run typecheck
npm run rehearse        # the script, as text, against the running chat model: FORNAX_URL, CHAT_MODEL, RUNS
```

## Optional: cues for a recording

For timing a recording, the app can report what happens to the dev server, which writes each as a line of JSON. Off
unless asked for, and only in `npm run dev`:

```sh
VITE_CUES=1 CUES_FILE=/tmp/harbour-cues.jsonl npm run dev
```

Each line has a `cue` and `t`, the time in ms since the epoch: `listening-started`, `listening-stopped` (with the
text heard and when the speech ended), `speech-started` (with its latency), `piece-started` (each sentence as it
starts playing), `price` (when the sentence quoting the Presidential Suite's price starts playing, with `endsAt`,
where in it the price ends, as a share of its text), `speech-ended` (`interrupted` if cut off), `booking` and
`confirmed`.

`npm run dry-run` uses them: it plays five recorded lines into the app as its microphone in a headless Chromium at
phone size (drawn at twice its size, so the clip is 780 x 1688), cuts in just as she says the suite's price, and
writes an MP4 of the screen with both voices. See the top of `scripts/dry-run.ts` for its settings.

## Licence

Apache License 2.0, as the rest of Mauna.
