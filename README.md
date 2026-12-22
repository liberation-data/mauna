# Mauna

![Mauna: realtime voice on your own hardware](docs/brand/readme-splash.jpg)

Mauna serves live speech to text and text to speech on your own hardware, with open models running on your GPU
through [Fornax4j](https://fornax4j.org): the audio never leaves the machine. It speaks the Deepgram protocol today,
the first of its compatibility layers, so a voice app pointed at Mauna hears and speaks with the same code.

Mauna runs as a plugin in a Fornax4j server: inside it, with the models it already has loaded, so there is no
second copy on the GPU ([docs/fornax4j-plugin.md](docs/fornax4j-plugin.md)). It also runs on its own.

*Mauna* is the Hawaiian word for mountain, from the same Austronesian root as Māori *maunga* and Samoan *mauga*.

> Status: early. Pre-recorded transcription works (`POST /v1/listen` with a WAV or raw linear16 body, or on Linux
> MP3, FLAC, Opus or Vorbis). The listen socket speaks Deepgram's protocol over Fornax4j's live transcription, for a model whose engine transcribes live;
> for one that doesn't, it closes with 1011 and says so. The speak socket (`/v1/speak`) speaks each flush as linear16 at the `sample_rate` asked for,
> 8000 to 48000 Hz (24000 unless asked), resampled from the model's own; its audio streams sentence by sentence, each sent as soon as Fornax4j has spoken it.
> `POST /v1/speak` answers with the whole text spoken, in a WAV file. Both take a local voice (`model=kokoro-af_heart`),
> or no `model` for the configured one; any other `model`, a Deepgram voice name among them, is a 400 that names the
> voices on offer, and
> `GET /v1/models` lists them all, with each voice's language, gender, accent and readable name where the model or the voice id says.

## What it will do

- **Listen:** a WebSocket for live transcription. Partial text as it firms up, voice-activity endpointing and
  utterance-end events, and a vocabulary bias (keyterms). Deepgram's `listen` message shapes: `Results`,
  `SpeechStarted`, `UtteranceEnd`.
- **Speak:** a WebSocket for streamed speech, sentence by sentence, as linear16. Deepgram's `Speak`, `Flush`, `Clear` and
  `Close` control messages, so a reply can be cut short when someone talks over it.
- **Realtime:** a WebSocket at `/v1/realtime` compatible with OpenAI's Realtime API as a transcription session:
  `session.update`, `input_audio_buffer` events in; deltas and each turn's completed transcript out. Browsers use its
  short-lived tokens (`/v1/realtime/client_secrets`). Speech to speech is not served.
- **Pre-recorded:** transcription of a whole file over REST.
- **Keys:** short-lived tokens (`/v1/auth/grant`) a server can give a browser, so no long-lived secret reaches the page.
- **Sessions:** many at once, each holding its memory through Fornax4j's model pool.

Targets on a GPU: first words within about 300 ms of speech, first audio within about 200 ms of a request. These are
goals, not measurements.

## How it fits together

| Layer | What it does |
|---|---|
| Your app | Browser, phone or server, using Deepgram's SDKs or plain WebSockets |
| Mauna | The protocol: listen and speak sockets, pre-recorded transcription, scoped keys, sessions. A plugin inside a Fornax4j server: yours, or the one `mauna` runs in its own process |
| Fornax4j | Streaming transcription and sentence-streamed speech, in-process on the JVM |
| Your GPU | Vulkan, Metal or CUDA, with the weights loaded between calls |

The streaming engines are Fornax4j library features, useful without Mauna. Mauna is the server and the protocol.

## Models

| Model | Does | Licence |
|---|---|---|
| Whisper | Speech to text, live and pre-recorded, many languages | MIT |
| Qwen3-ASR | Speech to text, pre-recorded only: Fornax4j 0.4.0 doesn't transcribe it live, so the listen socket closes with 1011 for it | Apache-2.0 |
| Kokoro | Text to speech, many voices | Apache-2.0 |

## Compatibility

Mauna aims at a documented subset of Deepgram's listen, speak and pre-recorded APIs, written down in
[docs/compatibility.md](docs/compatibility.md) and tested against Deepgram's own Python and JavaScript SDKs
(`./gradlew compatTest`). Its `/v1/realtime` socket is compatible with OpenAI's Realtime API as a transcription
session, as the same page says, and the same task tests it against OpenAI's own Python and JavaScript SDKs.
Moving a client over: [docs/switching-from-deepgram.md](docs/switching-from-deepgram.md).
Its answers are also checked against recorded fixtures kept outside this repository, when `MAUNA_RECORDED_FIXTURES`
points at them: the transcript, every word and its timing, sentences, and the answer's fields.
Mauna is a Liberation Data project. It is not affiliated with Deepgram or OpenAI; their names are trademarks of their owners.

## Build and run

Mauna needs JDK 25 to build, and runs on Java 22 or later.

```
./gradlew build
./gradlew run          # or ./gradlew installDist, then build/install/mauna/bin/mauna
```

`mauna` runs a Fornax4j server in its own process, with Mauna as its plugin, and runs the models on this machine's GPU:
Whisper to transcribe live and pre-recorded, Qwen3-ASR pre-recorded only, Kokoro to speak, from the Hugging Face cache.
At start, it downloads only the models `MAUNA_LISTEN_MODEL` and `MAUNA_SPEAK_MODEL` name, when they are Fornax4j
catalogue names (`whisper-base.en`, `kokoro`) not on disk yet, as `fornax pull` would, saying so in the log, and no
other model. `HF_HUB_OFFLINE`, `HF_TOKEN` and the rest of the Hugging Face variables apply as they do to `fornax pull`,
and a download that fails stops `mauna` with one line saying why (exit status 2, or 1 for a network failure or the Hub's
rate limit, worth trying again). Any other model must be on disk already: `fornax pull` fetches one. Then the server
loads the models they name before Mauna starts listening, saying so in the log, so Mauna's "listening" line means ready
and the first caller doesn't wait for a model to load; a model that can't load stops `mauna`, saying why.
`MAUNA_PRELOAD=off` leaves each to load on its first use instead, for a machine whose GPU is shared. (A Hugging Face
reference not on disk yet is downloaded then, as `fornax server -m` does; with preloading off it must be on disk
already.) Models stay loaded between calls; the Fornax4j server unloads one left unused for 15 minutes, its default
idle timeout, and loads it again on its next call. The Fornax4j
server's own API (`/v1`, as `fornax server` serves it) is there too, on `127.0.0.1` on a free port, which the log says,
so it never takes the port of a `fornax server` of your own. It behaves as a `fornax server` started without options
does: a request naming a model not on disk is refused rather than downloaded, and a model is downloaded only when a
caller asks for it (`POST /v1/models/ID/download`). It needs `MAUNA_API_KEY` when that is set; otherwise any program on
this machine can use it, chat, image and other models on disk included, as with a `fornax server` without keys. The
distribution carries Fornax4j's natives for the platform it's built on; `-Pmauna.natives=macos-aarch64-metal` (or
`linux-x86_64-vulkan`) builds one for the other. Fornax4j's own `FORNAX_*` variables configure its engines as they do
anywhere, but not those only the `fornax` command reads: `FORNAX_API_KEY` and `FORNAX_KEYS_FILE` don't guard this server
(`MAUNA_API_KEY` does), and it reads no `FORNAX_DATA_DIR`: its pins last until `mauna` stops.

With `FORNAX_SERVER` set (or a model's own `FORNAX_MODEL_<ID>_SERVER`), Mauna runs instead over that remote Fornax4j
server's models, on its own, with no server in its process.

It listens on `127.0.0.1:54155`, so only this machine can reach it. Environment variables change that:

| Variable | Default | Means |
|---|---|---|
| `MAUNA_HOST` | `127.0.0.1` | The address to bind. Any address but loopback needs `MAUNA_API_KEY`, which then opens the Fornax4j server in `mauna`'s process too: per-user keys alone are not enough there, as the server requires a key of its own for anything past loopback. Over a remote Fornax4j server (`FORNAX_SERVER`), per-user keys alone still do. |
| `MAUNA_PORT` | `54155` | The port; `0` picks a free one. |
| `MAUNA_API_KEY` | none | The master key, sent as `Authorization: Token <key>`; the Fornax4j server in `mauna`'s process takes it too, as `Bearer <key>`. It mints short-lived tokens for clients (`POST /v1/auth/grant`, used as `Bearer <token>`), so a browser or device never holds the key. Without it, Mauna, and the Fornax4j server in `mauna`'s process, answer anyone on this machine. |
| `MAUNA_LISTEN_MODEL` | the first loaded | The local model that transcribes for clients that name one of Deepgram's (`nova-3`), or one of OpenAI's on `/v1/realtime` (`gpt-4o-transcribe`). For the listen socket it must be one that transcribes live: a Whisper model (`whisper-base.en`, `whisper-large-v3-turbo`). `mauna` downloads it at start if it is a Fornax4j catalogue name not on disk yet, and while `MAUNA_PRELOAD` is on loads it before Mauna listens, downloading a Hugging Face reference not on disk yet too; any other must be on disk already. Unset, a model already on disk is used, and nothing is downloaded. |
| `MAUNA_SPEAK_MODEL` | the first loaded | The local model that speaks for clients that name no voice. Downloaded at start as `MAUNA_LISTEN_MODEL` is. |
| `MAUNA_SPEAK_VOICE` | the model's default | The voice it speaks in (`af_heart` for Kokoro). A client naming another local model gets that model's default; one naming `<model>-<voice>` gets that voice. |
| `MAUNA_SPEAK_SPEED` | the model's own pace | How fast speech is when a client asks no `speed`: 0.7 to 1.5, 1 being the model's own pace. A client's `speed` wins. Kokoro paces itself to it; any other voice speaks at its own pace and is stretched to it, keeping its pitch. Any other value stops Mauna at start. |
| `MAUNA_SPEAK_PRONOUNCE` | `Mauna=Mau-na` | How to say words a voice would say wrong, as `word=spelling` pairs, comma-separated (`Mauna=Mau-na,Kea=Kay-ah`), or `none`. Each word is matched whole and with its case, and the voice is given the spelling in its place (a text over the 4096 characters Fornax4j's voices take once spelled is said as sent); what a client sent is still what is counted (`dg-char-count`). Kokoro says Mauna's own name so it is heard as "Mana" until it is spelled `Mau-na`. Setting this replaces the default, so list `Mauna=Mau-na` too to keep it. |
| `MAUNA_WORKING_SOUND` | `typing` | The working sound a speak socket plays while a voice agent is busy, when `StartWorking` names none: `typing`, `ambience`, `hum`, one of `MAUNA_WORKING_SOUNDS`, or `off` to refuse working sounds. [docs/working-sounds.md](docs/working-sounds.md) has the rest. |
| `MAUNA_WORKING_LEVEL` | `-30` | The level working sounds play at, in dB (RMS, below full scale), from -50 to -12. |
| `MAUNA_WORKING_SOUNDS` | none | A folder of WAV files, each a working sound named by its file name, checked as Mauna starts. |
| `MAUNA_PRELOAD` | `on` | `on` loads `MAUNA_LISTEN_MODEL` and `MAUNA_SPEAK_MODEL` at start, before Mauna listens; `off` loads each on its first use, for a machine whose GPU is shared. Only `mauna` reads it: in a Fornax4j server of your own, `fornax server -m` loads models at start, and over a remote one (`FORNAX_SERVER`) that server loads its own. |
| `MAUNA_ALLOWED_ORIGINS` | none | Web origins whose pages may call, comma-separated (`http://localhost:5173`), or `*`; the Fornax4j server in `mauna`'s process allows the same ones, so `*` lets any web page use Mauna and the embedded Fornax4j API. Mauna refuses any other page, since a page you visit could otherwise reach a server on your own machine. On loopback it also refuses a request addressed to any name but `localhost` or a loopback address. |
| `MAUNA_DATA_DIR` | `$XDG_DATA_HOME/mauna`, else `~/.local/share/mauna` (Linux), `~/Library/Application Support/Mauna` (macOS), `%LOCALAPPDATA%\Mauna` (Windows) | Where Mauna keeps per-user keys and usage. One Mauna per data folder at a time: a second on the same folder, standalone or in a Fornax4j server, refuses to start, so give each its own, and so does one that can't write the folder. `mauna keys` works on a folder in use. |
| `MAUNA_MAX_SOCKETS_PER_KEY` | `8` | How many sockets (listen, realtime and speak together) a per-user key may hold open at once, the tokens it minted included. One more is refused with HTTP 429 before the upgrade. The server logs a warning naming the key by its id, never its secret: at a key's first refusal, then at most one a minute with the count while refusals go on, so a key's holder can't flood the log. `0` for no limit. |
| `MAUNA_MAX_SOCKETS_MASTER` | `64` | The same for the master key and its tokens, or for anyone on this machine when Mauna has no key. |

### In a Fornax4j server

The plugin jar is on Maven Central, as the `fornax-plugin` classifier of `org.fornax4j:mauna`, and
`./gradlew pluginJar` builds it as `build/libs/mauna-<version>-fornax-plugin.jar` (`./gradlew build` does too): Mauna as a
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

Once a key has been made, Mauna asks every caller for one, even after the last is revoked or `keys.json` is deleted while it runs, and, over a remote Fornax4j server (`FORNAX_SERVER`), per-user keys alone let it bind beyond loopback (with the server in `mauna`'s own process, that takes `MAUNA_API_KEY`). Deleting `keys.json` while Mauna is stopped makes it keyless again.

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

## Docs as Markdown

Each [release](https://github.com/liberation-data/mauna/releases) attaches these docs as Markdown, to give to an
assistant: `mauna-docs-<version>.zip`, and the same pages in one file, `mauna-docs-<version>.md`.

## Licence

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE). The plugin jar bundles the libraries it runs with; NOTICE
lists them and their licences, and the jar carries their licence and notice files under `META-INF/licenses/`.
