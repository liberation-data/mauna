# Changelog

## 0.4.2

Mauna is built against Fornax4j 0.4.8, and its plugin runs in a Fornax4j 0.4.8 server or later, as 0.4.1's did.
Working sounds no longer hold speech back: a sound after speech starts where that speech has played, not where it was
sent, and a switch between sounds fades the old one under the new one, so speech after them waits only for the 100 ms
of sound sent ahead. The Harbour Light example now uses Mauna's working sound.

### Other changes

- A working sound asked for after speech begins once that speech has played, not once it has been sent. Speech is
  sent faster than it plays, so the sound's frames queued behind the rest of it at the client, and the reply after the
  sound waited behind that much sound, not the 100 ms lead. Now the sound's first frame is sent 100 ms before the
  speech ends, and the same goes for a sound playing on after speech flushed before it
  ([#88](https://github.com/liberation-data/mauna/issues/88)).
- Another working sound taking over fades the old one out under the new one's first frames. Its fade used to be sent
  ahead of them, so speech just after a switch could wait behind 220 ms of sound, not the 100 ms lead
  ([#90](https://github.com/liberation-data/mauna/issues/90)).
- The Harbour Light example uses Mauna's working sound in place of its own: it sends `StartWorking` with `typing` as
  she begins pricing the stay or charging the card, and her reply's speech ends it. It plays the sound's frames, between
  `WorkingStarted` and `WorkingStopped`, as no part of her reply, so cut-ins and timing go by her speech alone. Its own
  recording, `VITE_TYPING_SOUND` and the 1.5 s it held her reply after a charge are gone, and the e2e run times the
  charge's reply from when she begins the charge. It needs Mauna 0.4.1 or later
  ([#54](https://github.com/liberation-data/mauna/issues/54)).
- Harbour Light's e2e run and dry run time the guest's answer to "on file?" from the end of the desk's audio, 150 ms
  before it, not from Whisper's time for "file?". That time moved by over 100 ms from run to run on the same audio,
  and with it the answer across the 300 ms the app takes as an answer, so the check failed now and then
  ([#93](https://github.com/liberation-data/mauna/issues/93)).

## 0.4.1

Mauna is built against Fornax4j 0.4.8, and its plugin runs in a Fornax4j 0.4.8 server or later, as 0.4.0's did. New:
the speak socket says where a working sound starts and stops (`WorkingStarted`, `WorkingStopped`), so a client can
tell the sound from the reply; a 503 says when to try again; and CI and the release build on a pinned JDK.

### New

- The speak socket says where a working sound starts and stops. `WorkingStarted`, naming the sound, comes just before
  its first frame, and `WorkingStopped` just before the first frame that isn't the sound alone: the reply's speech, with
  the fade mixed under it, or nothing more after `StopWorking`, `Close`, `Clear` or the 15-second stop. They come in
  order with the audio, as `Flushed` does. So a client that ties audio to the `Speak` it asked for can tell the sound
  from the reply. A socket that never sends `StartWorking` gets neither, so Deepgram's clients see no change
  ([#82](https://github.com/liberation-data/mauna/issues/82)).

### Other changes

- A 503 from Mauna says when to try again: `Retry-After: 1`, as the Fornax4j server's own 503s do. Mauna answers a 503
  when there's no room for a model, when the server it runs in couldn't decide on a call just now, or when that server's
  audio decoder takes too long or the server is stopping ([#73](https://github.com/liberation-data/mauna/issues/73)).

### Build

- CI and the release workflow get their JDK from `.github/jdk-pins.txt`, at an exact Temurin build checked by SHA-256
  before it unpacks (`.github/actions/setup-jdk`), and a CI check fails a job that gets one another way it knows
  (a direct `setup-java`, a JDK install in a step). Before, `setup-java` took whatever build the runner image or
  Adoptium served ([#81](https://github.com/liberation-data/mauna/issues/81)).

### Docs

- The plugin docs say how to run GGUF chat models beside Mauna in a Fornax4j 0.4.7 or 0.4.8 server, which can't load
  them once Mauna has listed its models: start it with `-Dfornax.library.path` or `FORNAX_LIBRARY_PATH`, until
  Fornax4j 0.4.9 ([#79](https://github.com/liberation-data/mauna/issues/79)).

## 0.4.0

Mauna is built against Fornax4j 0.4.8, and its plugin runs in a Fornax4j 0.4.8 server or later (for 0.4.4 to 0.4.7, use
Mauna 0.3.0). New: working sounds that fill a voice agent's pauses, ending a call from the speak socket, a
conversation's listen and speak sockets joined, so the caller's speech takes back a pending end, and
`MAUNA_SPEAK_SPEED`, a default speech speed.

### New

- Working sounds: a speak socket can fill a voice agent's pauses with a soft sound until its next reply begins
  (`StartWorking`, `StopWorking`), so a tool call isn't heard as a dropped line. Built in are `typing`, `ambience` and
  `hum`, generated in code; a client may add its own for its socket (`AddWorkingSound`), and a server its own from a
  folder of WAV files (`MAUNA_WORKING_SOUNDS`). The sound is sent paced, 100 ms ahead of where it plays, fades out
  under the reply's first 120 ms, and stops by itself after 15 seconds unless renewed. `MAUNA_WORKING_SOUND` sets the
  default (or `off`) and `MAUNA_WORKING_LEVEL` the level. `GET /v1/speak/working` returns a clip, for clients that
  stitch their audio. These are Mauna's own messages: Deepgram's clients never send them. docs/working-sounds.md has
  the details ([#40](https://github.com/liberation-data/mauna/issues/40)).
- Ending a call: `EndAfterSpeech` on the speak socket ends the conversation for an agent that hangs up. What is left is
  spoken (and flushed), and once it has played and a grace window has passed (`grace_ms`, 2 s by default), Mauna sends
  `ConversationEnded` with the app's `reason` and closes the socket. `CancelEnd`, or a `Speak`, `Flush`, `Clear` or
  `StartWorking`, takes it back, answered with `EndCancelled`. The speak socket doesn't hear the caller, so an app
  sends `CancelEnd` when its listen socket hears them in the grace window. docs/ending-a-call.md has the details and
  how to give an agent an `end_call` tool ([#47](https://github.com/liberation-data/mauna/issues/47)).
- `MAUNA_SPEAK_SPEED` sets how fast speech is when a client asks no `speed`, 0.7 to 1.5, as `speed=` takes. Fornax4j's
  voices all take a speed from its 0.4.7: Kokoro paces itself, and any other voice is stretched to it, keeping its
  pitch ([#64](https://github.com/liberation-data/mauna/issues/64)).
- An app can join a conversation's listen socket (or `/v1/realtime`) and speak socket with the same `conversation=<id>`,
  under the same key. Then the caller's speech cancels a pending `EndAfterSpeech` by itself (`EndCancelled` with the
  cause `caller_speech`), and the conversation's end sends `ConversationEnded` on the listen socket too and closes it.
  Sockets without `conversation` work as before ([#56](https://github.com/liberation-data/mauna/issues/56)).

### Behaviour changes

- The plugin runs in a Fornax4j 0.4.8 server or later, as Mauna now builds on 0.4.8, not 0.4.4: it tells a server's
  refusal of a model call by 0.4.8's `RefusedException`, which an older server doesn't have. In an older 0.4 server it
  refuses to start, saying which Mauna runs there: 0.3.0 in 0.4.4 to 0.4.7, 0.2.0 in 0.4.0 to 0.4.3, 0.1.0 in 0.3
  ([#66](https://github.com/liberation-data/mauna/issues/66),
  [#75](https://github.com/liberation-data/mauna/issues/75)).
- On a Fornax4j server that loads models only when told to, a request to a model not loaded is now a 409
  (`MODEL_NOT_LOADED`) naming the model, the memory it needs and how to load it, not a 503 that said only to read the
  server's log. `GET /v1/models` says whether each model is loaded (`metadata.loaded`)
  ([#29](https://github.com/liberation-data/mauna/issues/29)).
- A live stream no longer sends the word or two Whisper writes for a hum, a breath or a click as a final: such a final
  (only sound tags such as `[Music]`, or one or two words over a steady sound, or none heard with a probability of at
  least 0.35 over at least 100 ms) is sent empty, with its times and `speech_final` kept, so a voice agent doesn't
  answer a word nobody said. With endpointing on, only words a final kept now count toward `UtteranceEnd`.
  `stray_words=keep` on `/v1/listen` sends them as before. The stream's summary counts them
  ([#58](https://github.com/liberation-data/mauna/issues/58)).
- Mauna's sockets no longer take WebSocket compression (`permessage-deflate`) when a client offers it. Node's built-in
  WebSocket sometimes dropped a compressed message that came with the close, so about one stream in ten closed 1006
  without its last `Results` and `Metadata` ([#59](https://github.com/liberation-data/mauna/issues/59)).
- As a plugin in a Fornax4j server that refuses a model call (an access policy's or its allowed-models file's 403, or
  its 503 where it couldn't decide), Mauna now answers that status in a plain reason, on every route that calls a
  model and as a socket opens (a socket already open closes with 1011 and the same reason), not a 500 saying its
  configured model isn't there. A server with a usage recorder or an access policy still refuses Mauna's calls, as
  0.4.8 has no way for a plugin's own listener to make them for the request that asked: Mauna answers its 503 until
  Fornax4j has one ([#66](https://github.com/liberation-data/mauna/issues/66)).

### Other changes

- On `/v1/realtime`, deltas no longer stop for the rest of an item when a guess rewrites its last words, or when a
  final part way through it (a long turn's 30 s window, or a hum's final sent empty) rewrites what they sent. A delta
  now sends only the words two guesses in a row agree on, so a word (in Chinese, Japanese, Thai and other scripts with
  no spaces between words, a character) goes out a guess after it is heard, and words a guess makes up at its end and
  the next one drops are never sent. `completed` still has the whole transcript
  ([#60](https://github.com/liberation-data/mauna/issues/60)).

### Docs

- The docs download, `mauna-docs-<version>.zip` and `.md`, has its relative links and images made absolute at the
  release's tag, so they still work read anywhere else. The Mauna page also serves its own Markdown (`index.md`), a
  sitemap and the latest docs as `docs.zip` ([#19](https://github.com/liberation-data/mauna/issues/19)).

## 0.3.0

Mauna is built against Fornax4j 0.4.4, and its plugin runs in a Fornax4j 0.4.4 server or later (for 0.4.0 to 0.4.3,
use Mauna 0.2.0). New: a `/v1/realtime` transcription session compatible with OpenAI's Realtime API, compressed
uploads to `POST /v1/listen`, and models loaded as `mauna` starts.

### New

- A `/v1/realtime` WebSocket, compatible with OpenAI's Realtime API as a transcription session, over the same local
  models as `/v1/listen`: `session.update` (the GA fields, and the beta's), `input_audio_buffer.append`, `commit` and
  `clear` in; `session.created` and `updated`, `speech_started` and `speech_stopped`, `committed`, transcription
  `delta`s and `completed`, `cleared`, `failed` and `error` out. Turns end on silence (`server_vad`, `semantic_vad`
  taken as it) or at the client's commit (`turn_detection: null`). OpenAI's transcription model names mean
  `MAUNA_LISTEN_MODEL`; a local model's id is used as given. Audio is 24 kHz PCM, or G.711 μ-law or A-law at 8 kHz
  (`audio/pcmu`, `audio/pcma`), as telephony sends it. Keys, socket limits and usage (endpoint `realtime`) are those of
  `/v1/listen`; an idle socket is closed after 10 minutes, so a push-to-talk client may pause between turns. Browsers
  authenticate with OpenAI's subprotocol form, which takes a short-lived token only, never a key, minted by the new
  `POST /v1/realtime/client_secrets` in OpenAI's shape. Nothing is sent to OpenAI. docs/compatibility.md has the
  details ([#2](https://github.com/liberation-data/mauna/issues/2)).
- `./gradlew compatTest` runs OpenAI's own Python and JavaScript SDKs (`openai` 3.72.0 and 7.77.0, pinned in
  `compat/openai-python` and `compat/openai-js`) against the `/v1/realtime` transcription session and
  `POST /v1/realtime/client_secrets`, on scripted engines, with their base URLs pointing at Mauna; CI runs them beside
  Deepgram's ([#2](https://github.com/liberation-data/mauna/issues/2)).
- `mauna` loads the models `MAUNA_LISTEN_MODEL` and `MAUNA_SPEAK_MODEL` name as it starts, before Mauna listens, so the
  first caller no longer waits for a model to load, and "listening" in the log means ready. `MAUNA_PRELOAD=off` loads
  each on its first use instead ([#41](https://github.com/liberation-data/mauna/issues/41)).

### Behaviour changes

- **Breaking, for clients that name a Deepgram voice:** the speak socket and `POST /v1/speak` take Mauna's local voices
  by their own ids (`model=kokoro-af_heart`, or a model's id for its default voice) and no longer map Deepgram's voice
  names to the configured voice. `model=aura-2-thalia-en` is now a 400 that names the voices on offer, as any unknown
  voice is. A request with no `model` still speaks in the configured voice (`MAUNA_SPEAK_MODEL`,
  `MAUNA_SPEAK_VOICE`), so a Deepgram SDK call that names no voice keeps working. Transcription is unchanged: `nova-3`
  and Deepgram's other model names still map to `MAUNA_LISTEN_MODEL`
  ([#24](https://github.com/liberation-data/mauna/issues/24)).

### Other changes

- Mauna says its own name right. Kokoro guessed "Mauna" from its letters, and the guess was heard as "Mana"; Mauna now
  gives voices a spelling for words they say wrong, `Mauna=Mau-na` by default, set with `MAUNA_SPEAK_PRONOUNCE`
  (`word=spelling` pairs, or `none`). Only what the voice is given changes: a request's text, and its character count,
  are as the client sent them ([#27](https://github.com/liberation-data/mauna/issues/27)).
- CI and the release workflow fetch the build's dependencies from Maven Central in one step that tries a refused
  download again on the same host, 30, 60 and 120 s apart, and says what Central answered. The release fetches them
  before the approval, so `publish` and `verify-central` download nothing after it (RELEASING.md)
  ([#12](https://github.com/liberation-data/mauna/issues/12)).
- `POST /v1/listen` transcribes MP3, FLAC, and Opus or Vorbis in Ogg or WebM, and WAV holding μ-law or A-law,
  decoded by the Fornax4j server Mauna runs in, on Linux (kernel 6.7 or later). Elsewhere, and over a remote server, they stay a 415. Mauna
  is now built against Fornax4j 0.4.4, and its plugin runs in a 0.4.4 server or later
  ([#1](https://github.com/liberation-data/mauna/issues/1)).
- A live stream's summary in the log now says how the stream ended: by `CloseStream`, by the client closing (before or
  after `CloseStream`), as idle, or by a failure. A stream stopped before it finished also says how much of its audio
  came after its last final, so a stream with no finals explains itself
  ([#22](https://github.com/liberation-data/mauna/issues/22)).

## 0.2.0

Mauna's Java packages are now `org.fornax4j.mauna`, as Fornax4j's are `org.fornax4j` from its 0.4.0. Mauna is built
against Fornax4j 0.4.0, and each release now attaches its docs as Markdown.

### Behaviour changes

- **Breaking, for a Fornax4j server's plugins file:** the plugin jar's entry point is now
  `org.fornax4j.mauna.MaunaPlugin`, named in `META-INF/services/org.fornax4j.api.plugin.ServerPlugin`, so it runs in a
  Fornax4j 0.4.0 server or later; for a 0.3 server, keep Mauna 0.1.0. Moving to 0.4.0, point `plugin.mauna.jar` at
  `mauna-0.2.0-fornax-plugin.jar` and set `plugin.mauna.sha256` to its SHA-256
  ([docs/fornax4j-plugin.md](docs/fornax4j-plugin.md)). The `plugin.mauna.*` settings are unchanged
  ([#5](https://github.com/liberation-data/mauna/issues/5)).
- Code that uses Mauna's classes from Java changes its imports from `org.liberationdata.mauna` to
  `org.fornax4j.mauna`. The `mauna` command, its settings and its HTTP and WebSocket API are unchanged.
- Mauna's log lines are now under `org.fornax4j.mauna`, so a level set for `org.liberationdata.mauna` in a logging
  configuration goes under `org.fornax4j.mauna`, and one set for `org.fornax4j` (Fornax4j's own) applies to Mauna's
  too.

### Docs

- Each release attaches Mauna's docs as Markdown: `mauna-docs-<version>.zip`, and the same pages in one file,
  `mauna-docs-<version>.md`, each with a `.sha256`. `scripts/docs-bundle.sh` makes them, and the `llms.txt` and
  `llms-full.txt` the Mauna page serves ([#8](https://github.com/liberation-data/mauna/issues/8)).

## 0.1.0

The first release: Mauna on Maven Central as `org.fornax4j:mauna`, with its plugin jar as the `fornax-plugin`
classifier, built against Fornax4j 0.3.15.
