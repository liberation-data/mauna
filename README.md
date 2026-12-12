# Mauna

**Realtime voice on your own hardware.**

Mauna serves live speech to text and text to speech over a Deepgram-compatible API, with open models running on your
own GPU through [Fornax4j](https://fornax4j.org). Point a voice app's WebSockets at Mauna instead of a cloud service,
and it hears and speaks with the same code: the audio never leaves the machine.

Mauna runs as a plugin in a Fornax4j server: inside it, with the models it already has loaded, so there is no
second copy on the GPU ([docs/fornax4j-plugin.md](docs/fornax4j-plugin.md)). It also runs on its own.

*Mauna* is the Hawaiian word for mountain, from the same Austronesian root as Māori *maunga* and Samoan *mauga*.

> Status: early. Pre-recorded transcription works (`POST /v1/listen` with a WAV or raw linear16 body). The listen
> socket speaks Deepgram's protocol over Fornax4j's live transcription, for a model whose engine transcribes live;
> for one that doesn't, it closes with 1011 and says so. The speak socket (`/v1/speak`) speaks each flush as linear16 at the `sample_rate` asked for,
> 8000 to 48000 Hz (24000 unless asked), resampled from the model's own; its audio streams sentence by sentence, each sent as soon as Fornax4j has spoken it.
> `POST /v1/speak` answers with the whole text spoken, in a WAV file. Both take Deepgram's voices (`model=aura-2-thalia-en`)
> or a local one (`model=kokoro-af_heart`); any other `model` is a 400 that names the voices on offer, and
> `GET /v1/models` lists them all, with each voice's language, gender, accent and readable name where the model or the voice id says.

## What it will do

- **Listen:** a WebSocket for live transcription. Partial text as it firms up, voice-activity endpointing and
  utterance-end events, and a vocabulary bias (keyterms). Deepgram's `listen` message shapes: `Results`,
  `SpeechStarted`, `UtteranceEnd`.
- **Speak:** a WebSocket for streamed speech, sentence by sentence, as linear16. Deepgram's `Speak`, `Flush`, `Clear` and
  `Close` control messages, so a reply can be cut short when someone talks over it.
- **Pre-recorded:** transcription of a whole file over REST.
- **Keys:** short-lived tokens (`/v1/auth/grant`) a server can give a browser, so no long-lived secret reaches the page.
- **Sessions:** many at once, each holding its memory through Fornax4j's model pool.

Targets on a GPU: first words within about 300 ms of speech, first audio within about 200 ms of a request. These are
goals, not measurements.

## How it fits together

| Layer | What it does |
|---|---|
| Your app | Browser, phone or server, using Deepgram's SDKs or plain WebSockets |
| Mauna | The protocol: listen and speak sockets, pre-recorded transcription, scoped keys, sessions. A plugin inside the Fornax4j server, or on its own |
| Fornax4j | Streaming transcription and sentence-streamed speech, in-process on the JVM |
| Your GPU | Vulkan, Metal or CUDA, with the weights loaded between calls |

The streaming engines are Fornax4j library features, useful without Mauna. Mauna is the server and the protocol.

## Models

| Model | Does | Licence |
|---|---|---|
| Qwen3-ASR | Speech to text, streaming | Apache-2.0 |
| Whisper | Speech to text, many languages | MIT |
| Kokoro | Text to speech, many voices | Apache-2.0 |

## Compatibility

Mauna aims at a documented subset of Deepgram's listen, speak and pre-recorded APIs, written down in
[docs/compatibility.md](docs/compatibility.md) and tested against Deepgram's own Python and JavaScript SDKs
(`./gradlew compatTest`).
Moving a client over: [docs/switching-from-deepgram.md](docs/switching-from-deepgram.md).
Its answers are checked against Deepgram's own, recorded once by `scripts/record-golden.sh` into
`src/test/resources/golden/deepgram`: the transcript, every word and its timing, sentences, and the answer's fields.
Mauna is a Liberation Data project. It is not affiliated with Deepgram; Deepgram is a trademark of its owner.

## Build and run

Mauna needs JDK 25 to build, and runs on Java 22 or later.

```
./gradlew build
./gradlew run          # or ./gradlew installDist, then build/install/mauna/bin/mauna
```

On its own, Mauna opens Fornax4j in-process and runs its models on this machine's GPU: Whisper and Qwen3-ASR to
transcribe, Kokoro to speak, from the Hugging Face cache (`fornax pull` fetches them). The distribution carries
Fornax4j's natives for the platform it's built on; `-Pmauna.natives=macos-aarch64-metal` (or
`linux-x86_64-vulkan`) builds one for the other. Fornax4j's own `FORNAX_*` variables configure it as they do anywhere.

It listens on `127.0.0.1:54155`, so only this machine can reach it. Environment variables change that:

| Variable | Default | Means |
|---|---|---|
| `MAUNA_HOST` | `127.0.0.1` | The address to bind. Any address but loopback needs `MAUNA_API_KEY`. |
| `MAUNA_PORT` | `54155` | The port; `0` picks a free one. |
| `MAUNA_API_KEY` | none | The master key, sent as `Authorization: Token <key>`. It mints short-lived tokens for clients (`POST /v1/auth/grant`, used as `Bearer <token>`), so a browser or device never holds the key. Without it, Mauna answers anyone on this machine. |
| `MAUNA_LISTEN_MODEL` | the first loaded | The local model that transcribes for clients that name one of Deepgram's (`nova-3`). |
| `MAUNA_SPEAK_MODEL` | the first loaded | The local model that speaks for clients that name one of Deepgram's voices (`aura-2-thalia-en`). |
| `MAUNA_SPEAK_VOICE` | the model's default | The voice it speaks in (`af_heart` for Kokoro). A client naming another local model gets that model's default; one naming `<model>-<voice>` gets that voice. |
| `MAUNA_ALLOWED_ORIGINS` | none | Web origins whose pages may call, comma-separated (`http://localhost:5173`), or `*`. Mauna refuses any other page, since a page you visit could otherwise reach a server on your own machine. On loopback it also refuses a request addressed to any name but `localhost` or a loopback address. |
| `MAUNA_DATA_DIR` | `$XDG_DATA_HOME/mauna`, else `~/.local/share/mauna` (Linux), `~/Library/Application Support/Mauna` (macOS), `%LOCALAPPDATA%\Mauna` (Windows) | Where Mauna keeps per-user keys and usage. One Mauna per data folder at a time: a second on the same folder, standalone or in a Fornax4j server, refuses to start, so give each its own, and so does one that can't write the folder. `mauna keys` works on a folder in use. |
| `MAUNA_MAX_SOCKETS_PER_KEY` | `8` | How many sockets (listen and speak together) a per-user key may hold open at once, the tokens it minted included. One more is refused with HTTP 429 before the upgrade. The server logs a warning naming the key by its id, never its secret: at a key's first refusal, then at most one a minute with the count while refusals go on, so a key's holder can't flood the log. `0` for no limit. |
| `MAUNA_MAX_SOCKETS_MASTER` | `64` | The same for the master key and its tokens, or for anyone on this machine when Mauna has no key. |

### In a Fornax4j server

`./gradlew pluginJar` builds `build/libs/mauna-<version>-fornax-plugin.jar` (`./gradlew build` does too): Mauna as a
plugin for a Fornax4j server, which a server's operator lists in its plugins file with the jar's SHA-256. Mauna then
speaks and listens with the server's models, on a listener of its own, loopback unless the plugins file says
otherwise. Its settings are the plugins file's `plugin.mauna.NAME` lines, under the variables' names above
(`plugin.mauna.MAUNA_SPEAK_MODEL = kokoro`), except where it listens, which the server sets, and the web origins it
allows, which are the server's (`--cors`). Each of the server's API keys opens it, as the master key does on its own.
[docs/fornax4j-plugin.md](docs/fornax4j-plugin.md) has the rest.

## Keys

Beyond the master key, an operator can give each user or app its own key, with its own scopes: `listen`, `speak`, `admin` (listen, speak, manage keys, see stats), or Deepgram's roles: `member` (listen and speak), `owner` (as `admin`). A key that manages keys can't make one with a scope it lacks, nor, if it expires, one that outlives it: a later expiry, or none, is refused with the limit named. The master key and the command line have no such limit. A key is shown once, when it is made, and Mauna stores only its hash.

```
mauna keys create --scope listen,speak --comment "lobby kiosk" --expires-in 90d
mauna keys list
mauna keys revoke <id>
```

Tools written for Deepgram's Manage API work too: `GET /v1/projects`, then `GET` and `POST /v1/projects/{id}/keys`, and `GET` and `DELETE /v1/projects/{id}/keys/{key_id}`, called with the master key or an `admin` key; any valid key or token may list the projects, as on Deepgram, where clients check a key that way. A user key can mint short-lived tokens (`/v1/auth/grant`) with its `listen` and `speak` scopes: a token never manages keys. Revoking a key, or its expiry, shuts it out within a second, along with its tokens and any socket it opened.

Once a key has been made, Mauna asks every caller for one, even after the last is revoked or `keys.json` is deleted while it runs, and per-user keys alone let it bind beyond loopback. Deleting `keys.json` while Mauna is stopped makes it keyless again.

## Usage

Mauna counts each key's use per day: requests, hours of audio transcribed, and characters spoken. As Deepgram bills what it serves, a request counts once it is served: a transcript answered, or a socket opened. One refused (audio it can't read, a body too large, a model that fails) counts nothing. It reports them as Deepgram's usage breakdown does, to the master key or an `admin` key:

```
GET /v1/projects/{id}/usage/breakdown?start=2026-12-01&end=2026-12-31&grouping=accessor
```

`grouping` is `accessor` (a key's id, or `master` or `anonymous`) or `endpoint` (`listen` or `speak`). `accessor` and `endpoint` also filter. Counts go to `usage.json` in the data folder every minute and when Mauna stops, and are kept for 400 days, so a report spans at most 400 days (by default, the 30 to today). A `usage.json` that isn't a usage file is moved aside to `usage.json.unreadable-<UTC time>` and a fresh one started; one in a newer format, written by a newer Mauna, is left alone, and this one keeps its counts in memory until it stops.

## Performance

Each transcription logs its timing: audio length, time to answer, and real-time factor (model time over audio time).
`GET /v1/stats` gives counts and recent p50/p95 per model to the master key, or to anyone on a keyless loopback Mauna;
never to a short-lived token. `bench/run.sh` times a fixed set of clips against a running Mauna and adds the numbers to
[`bench/results.md`](bench/results.md), newest first, so a change that slows Mauna shows.

## Licence

Apache License 2.0. See [LICENSE](LICENSE).
