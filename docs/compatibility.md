# Compatibility

Mauna answers a subset of Deepgram's API, in Deepgram's own shapes, so a Deepgram client can use it by changing only its base URL and key. This page says which subset.

Mauna is a Liberation Data project. It is not affiliated with Deepgram; Deepgram is a trademark of its owner.

## How it is checked

- **Deepgram's SDKs.** `./gradlew compatTest` runs Deepgram's Python SDK (`compat/python`) and JavaScript SDK (`compat/js`), at pinned versions, against a Mauna on a scripted engine. Each script uses the SDK as a Deepgram client would and checks every answer's fields, since both SDKs read answers leniently and skip a socket message they can't read. It needs [uv](https://docs.astral.sh/uv/) and Node, and fetches the SDKs the first time.
- **Deepgram's answers.** `scripts/record-golden.sh` recorded Deepgram's own answers to pre-recorded requests once, into `src/test/resources/golden/deepgram`. `GoldenTest` compares Mauna's transcript, words and their timings, sentences and fields with them.
- **Deepgram's socket messages.** `scripts/record-golden-streams.py` recorded what Deepgram sends on its listen and speak sockets once, into `golden/deepgram/streams`: a session with speech, a pause, a `Finalize` and a `CloseStream`; one with messages it can't read; and a speak session with a `Flush` and a `Clear`. `ListenGoldenTest` and `SpeakGoldenTest` check that every message Mauna sends has the fields Deepgram's of its kind has, no fewer and no more.
- **Deepgram's speak checks.** `scripts/record-speak-checks.py` recorded, into the same folder, what Deepgram does with each of several `speed`s on the speak socket and `POST /v1/speak`, and with a `Close` straight after a long `Speak`, with a `Flush` between and without. `SpeakGoldenTest` checks Mauna takes or refuses each speed as Deepgram did, with its status, code and message, and speaks what is left on `Close` as it did.

| SDK | Version tested |
|---|---|
| Python, `deepgram-sdk` | 7.22.0 |
| JavaScript, `@deepgram/sdk` | 5.22.0 |

## Supported

**Authentication.** Every request takes `Authorization: Token <key>` or `Bearer <token>`. A socket takes either as a subprotocol too.
- **Keys:** the master key, or a per-user key.
- **Tokens:** a short-lived token from `POST /v1/auth/grant`.

**Pre-recorded transcription: `POST /v1/listen`.**
- **The body** is the audio: a WAV file, or raw `linear16` with `encoding`, `sample_rate` and `channels`. Other formats (MP3, FLAC, Opus or Vorbis in Ogg, WebM, MP4/M4A, AAC, AIFF) are recognised and refused with a 415 that says what is read. So is a WAV holding anything but PCM or float (μ-law, A-law and MP3 are named), and an `encoding` other than `linear16`. Deepgram's SDKs raise their base API error for a 415, not their bad-request one: catch the base class.
- **Parameters:** `model`, `language`, `detect_language`, `punctuate`, `smart_format`, `paragraphs` and `replace`.
- **`language`** goes to a model that takes one. A model that detects the language itself gets none, rather than refusing a request that names one out of habit.
- **No `language`** means English, as it does for Deepgram's models, when the request names a Deepgram model (`model=nova-3`) or none: the local model is asked for `en` rather than left to detect, which can hear English as another language. A local model named by its id keeps its own default, which is to detect. `detect_language=true` and `language=multi` detect. The answer names `detected_language` only when `detect_language=true` asked for it, as Deepgram's does. The listen socket does the same.
- **The answer** is Deepgram's: `metadata`, and `results.channels[].alternatives[]` with `transcript`, `confidence` and `words`, plus `paragraphs` when asked for. Confidences are 1.0 for now: the local models don't report them.

**Live transcription: the `/v1/listen` WebSocket.**
- **Audio in:** `linear16` audio frames.
- **Messages in:** `KeepAlive`, `Finalize` and `CloseStream`.
- **Messages out:** `Results` (interim and final, with `is_final`, `speech_final` and `from_finalize`), `SpeechStarted` (with `vad_events`), `UtteranceEnd` (with `utterance_end_ms`), an `Error` for a message it can't read, and a closing `Metadata`.
- **An idle socket:** one that sends no audio and no message for 10 seconds is closed with 1011 and Deepgram's own reason, as Deepgram closes it. Send `KeepAlive` to hold it open.
- **Parameters:** those of pre-recorded transcription, plus `keyterm`, `keywords`, `interim_results`, `endpointing`, `utterance_end_ms` and `vad_events`.
- **The engine** is Fornax4j's live transcription, for a model whose Fornax4j engine transcribes live. A model that doesn't, or a remote Fornax4j server, which has no live transcription yet, closes the socket with 1011 and a reason that says so. A stream that fails part-way (the model fails, or it falls too far behind the audio) closes it with 1011 too. Times in `Results`, `SpeechStarted` and `UtteranceEnd` are seconds of audio sent, whatever the pace it is sent at.
- **`keyterm` and `keywords`** are the model's vocabulary, a hint it may follow: each `keyterm`, then each `keywords` term without its `:intensifier` (one of zero or less, asking for a word to be heard less, is left out). Fornax4j takes 500 characters of vocabulary in all: the first terms that fit are used, in the order sent, and the rest left out rather than the stream refused.
- **`endpointing`** is the silence that ends speech, giving `speech_final`. `endpointing=false` turns it off: finals then come at `Finalize`, `CloseStream`, or once 30 s of speech fill the model's window.

**Streamed speech: the `/v1/speak` WebSocket.**
- **Messages in:** `Speak`, `Flush`, `Clear` and `Close`.
- **`Close`** speaks what is left before the socket closes (1000), as Deepgram does: the audio of each flush waiting or being spoken, and its `Flushed`, then the audio of any text never flushed, with no `Flushed`. Messages after it are ignored. A client that wants to stop at once closes the socket itself, or sends `Clear` first.
- **Messages out:** an opening `Metadata`, `linear16` audio, `Flushed`, `Cleared` and `Warning`. A flush's audio comes a sentence at a time, each as soon as it is spoken (a long first sentence cut at a clause, so it starts sooner); after `Cleared`, none of the cleared speech's audio comes.
- **Parameters:** `model`, `encoding` (`linear16`), `sample_rate` (8000 to 48000: the model's speech is resampled to it), `speed` and `container` (`none`).
- **`speed`** is 0.7 to 1.5, ends included, Deepgram's range for aura-2, on the socket and `POST /v1/speak` alike. Any other number is refused at the handshake with Deepgram's own 400: `Bad Request`, `'speed' must be within documented range.`; one that isn't a number, with its `INVALID_QUERY_PARAMETER`, `Failed to deserialize query parameters: invalid float literal`. Deepgram neither clamps nor ignores it, so a client passing a speed through gets the same refusal from both. An empty `speed=` is taken as not asked, as any empty parameter is; Deepgram's answer to one wasn't recorded.
- **Model choice:** set `model` to a local voice, as `model=<model>-<voice>`, such as `kokoro-af_heart`; a local model's id alone gets its default voice, and no `model` gets the configured model and voice. Any other `model` is refused with a 400 that names the voices on offer, Deepgram's voice names (`aura-2-thalia-en`) among them: Mauna serves its local voices by their own ids. The opening `Metadata`'s `model_name` and `model_uuid` name the local model that speaks (`kokoro`), not the voice, as `POST /v1/speak`'s `dg-model-name` and `dg-model-uuid` do.
- **An idle socket** stays open 20 minutes with no message, as Deepgram's did when measured, so a client can open it before its reply is written. Its protocol has no `KeepAlive`.

**Speech: `POST /v1/speak`.**
- **The body** is `{"text": "..."}`: up to 2000 characters. That limit, and the speak socket's on the text it holds, are what bound a reply's length: a few minutes of speech at most. There is no separate cap on the audio's duration.
- **The answer** is the text spoken, as `linear16` in a WAV file (`audio/wav`), or raw with `container=none` (`audio/l16`), with Deepgram's `dg-model-name`, `dg-model-uuid`, `dg-char-count` and `dg-request-id` headers.
- **Parameters:** `model`, `encoding` (`linear16`), `container` (`wav` or `none`), `sample_rate` (8000 to 48000) and `speed` (0.7 to 1.5, as on the socket). The model is chosen as the speak socket chooses it.

**Models: `GET /v1/models`.** For any valid key or token, as the list of projects is.
- **`stt`:** each local model that transcribes, its `name`, `canonical_name` and `architecture` all its id, which is what `model=` takes.
- **`tts`:** each voice of each local model that speaks: `name` the voice's id, `canonical_name` the `<model>-<voice>` id that `model=` takes, `architecture` the model, `languages` the voice's language and `metadata.tags` `feminine` or `masculine`, where the model says. A model that doesn't list its voices has one entry, by its id.
  - **`metadata.display_name`:** the voice's readable name, for a voice picker, given where the voice id says it, as Deepgram gives it for some voices. A Kokoro-style id (a language letter, `f` or `m`, `_`, then the name in lower case, its words parted by `_`) gives its name with each word capitalised: `af_heart` is `Heart`, `bm_george` is `George`. Any other id has no `display_name`, rather than the id again. Send `canonical_name` back as `model=`, not the display name.
  - **`metadata.accent`:** what the voice's language says, for English only: `en-US` American, `en-GB` British, `en-AU` Australian, `en-IN` Indian. Other languages, and voices with no language, have none, rather than a guessed one.
  - `metadata`'s keys are in Deepgram's order (`accent`, `display_name`, `tags`), and a voice with none of them has no `metadata`.
- Deepgram's other fields (`uuid`, `version`, `batch`, `streaming`, `metadata.age` and the like) are left out rather than made up; all are optional in its schema. `include_outdated` is ignored.

**Projects and keys.** Every route here but the first takes the master key or an `admin` key.
- `GET /v1/projects`: one project, the data folder's, for any valid key, as Deepgram answers it (clients check a key this way); none without a data folder.
- `GET /v1/projects/{id}`: that project.
- `GET` and `POST /v1/projects/{id}/keys`: a scope may be Deepgram's `member`, `admin` or `owner`, or Mauna's own `listen` or `speak`, with an expiry.
- `GET` and `DELETE /v1/projects/{id}/keys/{key_id}`.

**Usage: `GET /v1/projects/{id}/usage/breakdown`.**
- **Parameters:** `start`, `end`, `grouping` (`accessor` or `endpoint`), `accessor` and `endpoint`.
- **Counts:** requests, hours of audio transcribed, and characters spoken.

Parameters Deepgram takes that Mauna doesn't act on are accepted and ignored, as Deepgram ignores ones it doesn't know. The usage breakdown is the exception: there Mauna refuses any parameter but its own five, rather than answer as if it had applied a filter.

## Known differences

- **An unknown message on the speak socket.** Deepgram closes the socket (1008, `DATA-0000`). Mauna answers with a `Warning` and carries on: no client sends one on purpose, and a warning is easier to find the cause of.
- **The words of an interim `Results`.** Deepgram's carry each word and its timing. Mauna's carry the transcript with an empty `words`: its engines' interim results are text alone.
- **Speech over REST with no `encoding`.** Deepgram answers in MP3. Mauna doesn't make MP3: it answers `linear16` in a WAV file, whose `Content-Type` says so. Ask for `encoding=linear16` to get the same from both.
- **A client that stops reading its socket.** Mauna drops it, with no close frame, once 4 MiB of messages wait to be written to it (thousands of `Results`), rather than hold them without limit. A client that sends all its audio before it reads anything may meet this on a long stream: read as you send.
- **`endpointing` below 100 ms or above 10 s.** Fornax4j's endpointing runs from 100 to 10000 ms, so Mauna holds a number to those bounds: Deepgram's default of 10 ms, and `endpointing=true`, wait 100 ms of silence. A voice agent's usual 300 to 1000 ms is as asked.
- **More than 500 characters of `keyterm`s.** Deepgram takes more. Mauna gives the model the first terms that fit 500 characters, and leaves the rest out.
- **The `message` of a listen socket's `Error`.** Deepgram echoes the whole message it couldn't read. Mauna echoes the first 32 characters, so an error can't be made to carry much of a client's text back.

## Not supported yet

| What | Issue |
|---|---|
| Compressed audio for pre-recorded transcription (MP3, Opus, FLAC) | #54 |

## Not planned

- **Audio intelligence:** summaries, topics, intents and sentiment.
- **Diarisation and redaction.**
- **Callbacks.**
- **Fetching audio from a URL:** Mauna takes the audio itself.
- **The Voice Agent API.**
- **Flux (`/v2/listen`).**
- **Billing, members and invitations.**
