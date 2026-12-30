# The Harbour Light

A phone-sized voice demo: you ring the front desk of a small hotel, The Harbour Light, and book a room by talking.
Everything runs on your machine: Mauna hears you and speaks the reply, the app decides what to say, with a small
chat model of its own on Fornax4j, and a booking card fills in as you go, with a running total. It is also a sample
client for Mauna: the microphone and the voice go through Deepgram's own JavaScript SDK (`@deepgram/sdk`), pointed at
Mauna.

The rooms are plain and believable: the Garden Room at $210 a night and the Harbour View Room at $280. The
receptionist gives names and prices, nothing more, and always ends her list with the Presidential Suite, at $4,800 a
night, as a joke she expects you to turn down. Take it, and ask for all the extras: she adds the limousine pickup,
the champagne, the rose petals and the string quartet, gives the total, and asks whether to put it on the card on
file. Say yes: she types it through, and it is declined.

**[Watch the demo](https://liberation-data.com/mauna/)**

> **Needs Mauna 0.4.1 or later,** or Mauna built from this checkout ([step 1](#run-it)). The typing heard while she
> works is Mauna's working sound, and the app tells it from her speech by the `WorkingStarted` and `WorkingStopped`
> messages 0.4.1 added.

<img src="docs/declined.png" width="390" alt="The Harbour Light at phone size: the booking card, Declined, with the Presidential Suite for two nights and all four extras, $11,300 in all, above the end of the conversation and Call ended">

It is built on [Desk](https://www.npmjs.com/package/@liberation-data/desk)'s phone layout: one window filling the
screen.

## What it shows

- **Tap to talk, tap to cut in.** Tap Talk and speak; a pause ends your turn (Mauna's endpointing), or tap Finish.
  While she speaks, tap Cut in: she stops at once, and the app keeps what you heard. "I'll take it!", said over her
  offer of the suite, takes the suite. A tap as her last word ends (under 0.3 s of her reply left to play) answers
  her: she isn't cut off.
- **Totals from the app, not the model.** Asked for the extras, she prices the stay with a tool, `price_stay`, which
  works the total out from the catalogue, and asks to put it on the card on file. While she prices it, a keyboard
  clacks until she speaks: Mauna's working sound. The booking card fills in with the extras from your words.
- **The card on file.** Told yes, the model charges the whole stay to the card on file: the dates, guests and room
  from the booking card, which she is shown, and the add-ons. The tool refuses a charge missing any of them, and
  always declines; it is made up, with no card or processor behind it. The booking card becomes exactly the charged
  stay, and nothing changes it after that. While the charge goes through, a keyboard clacks until she speaks: a sound
  effect, named on screen as one. It is Mauna's working sound `typing`, which the app asks for on the speak socket
  (`StartWorking`) as she begins the call: her reply's speech fades it out, and the app stops it if she says nothing
  after it (`StopWorking`) or is cut off (`Clear`) ([Working sounds](../../docs/working-sounds.md)). The card shows Declined as
  she says so. Said after that, a goodbye ends the call: the app reads the line, and if it says goodbye, shows Call
  ended and sends no reply.
- **Streaming all the way.** Each sentence of the reply is sent to be spoken as soon as it is written, so she starts
  talking while the model is still writing the rest.
- **Structured state, not prose.** The card is driven by JSON the model writes after each of your turns, held to a
  JSON schema, checked against the catalogue, with the dates and totals worked out by the app, until the charge,
  which sets it to the charged stay.
- **Every model named on screen**, at the foot of the window.

## The models

Mauna hears and speaks; the app decides. Whisper and Kokoro are Mauna's: it listens and speaks with them. The chat
model is the app's own choice, asked for through Fornax4j's API, not part of Mauna: an app on Mauna can use any agent
or LLM to decide what to say.

| Does | Model | Asked for as |
|---|---|---|
| Hears you (Mauna) | Whisper large-v3-turbo (q5_0, whisper.cpp) | `whisper-large-v3-turbo` |
| Answers, and keeps the card (the app) | Qwen3 4B Instruct 2507 (Q4_K_M) | `qwen3-4b` |
| Speaks (Mauna) | Kokoro 82M, voice `af_heart`, at 1.15 times its pace | `kokoro-af_heart` |

Qwen3 4B was the smallest model tried that kept to the demo's script: 10 runs in 10 with `npm run rehearse`. Qwen3
0.6B and Qwen2.5 1.5B didn't keep to it, and Ministral 3 3B kept to it 4 runs in 5.

Among the chat model's tools, `look_up_catalogue` gives the rooms and add-ons with their prices. Until the
conversation has looked it up, the app looks it up itself before her reply and puts the call and its answer in the
history, as if she had made it, so no price is made up and her first reply doesn't wait for her to write the call.

## Run it

You need JDK 25 (to build Mauna), the `fornax` command (Fornax4j 0.4.8 or later), Node 22.18 or later, and the three
models in the Hugging Face cache (`fornax pull whisper-large-v3-turbo`, `fornax pull qwen3-4b`, `fornax pull kokoro`).

**1. Build Mauna's plugin** from this checkout, at the repository's root. The app names its voice by Mauna's own id
(`kokoro-af_heart`), and its working sounds, which take Mauna 0.4.1 or later:

```sh
./gradlew pluginJar     # build/libs/mauna-<version>-fornax-plugin.jar
```

**2. Start a Fornax4j server** with the three models and Mauna as its plugin. Put the jar step 1 built in a folder of
its own with a plugins file, `plugins.properties` (the file and its folder must be yours, and written by no one else),
naming that jar:

```properties
plugin.mauna.jar = mauna-<version>-fornax-plugin.jar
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
turn, 500 ms by default) change the defaults; see `src/config.ts`. A Mauna with keys wants `VITE_MAUNA_KEY`, best a short-lived token from `/v1/auth/grant`.

## How fast it is

From the end of the guest's speech to the first sound of the reply: **1.6 to 2.8 s**, over two dry runs of the
script (10 turns), median 2.4 s. The turns that call a tool first, looking up the catalogue or charging the card on
file, are the slowest; "I'll take it!" is the quickest. Measured by the dry run below, from the end of each line's
audio to the moment the reply's first audio played, on an AMD Ryzen AI Max+ 395 laptop (Radeon 8060S, Vulkan), with
nothing else on the GPU and other work on the CPU (load average about 10 on 32 threads). Of that time, about 0.5 s is
the pause that ends the turn.

Those dry runs came before the app looked the catalogue up for her: her first reply no longer waits for her to write
the call. In the end-to-end run below, on the same laptop with nothing else on the GPU (CPU load about 4), her first
reply starts 1.9 to 2.0 s after the guest stops, and as she prices the stay or charges the card, the typing sound
is asked for about 1.8 s after, when she begins the call.

Her pace is Kokoro's own speed setting, which Mauna's speak takes as `speed` and Fornax4j passes to the model, so
her pitch is untouched. Kokoro shortens speech by less than the factor asked: at 1.15 a reply takes 7 to 9%
less time, at 1.3 about 16% less.

## Tests and checks

```sh
npm test                # the catalogue, the card and its totals, how replies and cut-ins are sequenced
npm run typecheck
npm run rehearse        # the script, as text, against the running chat model: FORNAX_URL, CHAT_MODEL, RUNS
npm run e2e             # the whole call, spoken, with no browser: MAUNA_URL, FORNAX_URL, TIMING
```

CI runs the first two, and the build, on every pull request and push to main (the `harbour-light` job in
`.github/workflows/ci.yml`). The rehearsal and the e2e run need a running chat model, and for e2e a Mauna, so they are
run by hand.

`npm run e2e` runs the call end to end against a running Mauna and Fornax4j server, with no browser: the app's own
session and voice, with Mauna's speak played on a clock rather than speakers, and the guest's five lines played into
Mauna's listen socket in real time from `e2e/guest-1.wav` to `guest-5.wav` (Kokoro's `am_michael`; `RENDER=1 npm run
e2e` makes them again). The guest cuts in and answers as in the dry run. It fails if a line isn't heard as written, a
cut-in or the answer doesn't land as in the dry run, the card isn't declined at $11,300 with all four extras, the
goodbye doesn't end the call, or her finished replies aren't heard back word for word; with `TIMING=1`, also if her
first audio comes later than its limit: 3.0 s after the guest stops for a plain reply, 4.0 s for one that calls a tool,
and 5.0 s after she begins the charge for the reply after it (her speech, not the working sound). The CPU's load is printed with the times. See the top of
`scripts/e2e.ts`.

## Optional: cues for a recording

For timing a recording, the app can report what happens to the dev server, which writes each as a line of JSON. Off
unless asked for, and only in `npm run dev`:

```sh
VITE_CUES=1 CUES_FILE=/tmp/harbour-cues.jsonl npm run dev
```

Each line has a `cue` and `t`, the time in ms since the epoch: `listening-started`, `listening-stopped` (with the
text heard and when the speech ended), `speech-started` (with its latency), `piece-started` (each sentence as it
starts playing), `price` (when the sentence quoting the Presidential Suite's price starts playing, with `endsAt`,
where in it the price ends, as a share of its text), `on-file` (when the sentence asking to put it on the card on
file starts playing, with `endsAt`, where its "file" ends), `another` (when the sentence asking for another card starts
playing, with `endsAt`, where its "ano" ends), `speech-ended` (`interrupted` if cut off), `booking`,
`processing-started` (with `what`, `price` or `charge`; a price that turns into a charge gives a second, for the charge) and `processing-ended` (while she types, Mauna's working sound playing until her speech), `declined` (when the card shows Declined, with the
total) and `call-ended`.

`npm run dry-run` uses them: it plays five recorded lines into the app as its microphone in a headless Chromium at
phone size (drawn at twice its size, so the clip is 780 x 1688), cuts in just as she says the suite's price,
answers "Yes, please." as she finishes asking to put it on the card on file, cuts in again as she asks for
another card, and writes an MP4 of the screen with both voices. A beat after the call ends,
it shows an end card. See the top of `scripts/dry-run.ts` for its settings.

## Licence

Apache License 2.0, as the rest of Mauna.
