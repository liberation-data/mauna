# Compatibility

Mauna answers a subset of Deepgram's API, in Deepgram's own shapes, so a Deepgram client can use it by changing only its base URL and key. Its `/v1/realtime` socket is compatible with OpenAI's Realtime API as a transcription session ([below](#realtime-transcription-the-v1realtime-websocket)). This page says which subsets.

Mauna is a Liberation Data project. It is not affiliated with Deepgram or OpenAI; their names are trademarks of their owners.

## How it is checked

- **Deepgram's SDKs.** `./gradlew compatTest` runs Deepgram's Python SDK (`compat/python`) and JavaScript SDK (`compat/js`), at pinned versions, against a Mauna on a scripted engine. Each script uses the SDK as a Deepgram client would and checks every answer's fields, since both SDKs read answers leniently and skip a socket message they can't read. It needs [uv](https://docs.astral.sh/uv/) and Node, and fetches the SDKs the first time.
- **OpenAI's SDKs.** The same task runs OpenAI's Python SDK (`compat/openai-python`) and JavaScript SDK (`compat/openai-js`), at pinned versions, against the Realtime transcription session and `client_secrets` (see [Realtime](#realtime-transcription-the-v1realtime-websocket)). Their base URLs are the Mauna, so nothing is sent to OpenAI.
- **Recorded fixtures.** `GoldenTest`, `ListenGoldenTest` and `SpeakGoldenTest` compare Mauna's answers and socket messages with recorded fixtures kept outside this repository: the transcript, words and their timings, sentences and fields of pre-recorded answers; the fields of every message on the listen and speak sockets; and how each of several speak `speed`s and closes is taken. They run when `MAUNA_RECORDED_FIXTURES` points at the fixtures' folder, and skip otherwise.

| SDK | Version tested |
|---|---|
| Python, `deepgram-sdk` | 7.22.0 |
| JavaScript, `@deepgram/sdk` | 5.22.0 |
| Python, `openai` (with its `realtime` extra) | 3.72.0 |
| JavaScript, `openai` (with `ws` 8.23.3) | 7.77.0 |

## Supported

**Authentication.** Every request takes `Authorization: Token <key>` or `Bearer <token>`. A socket takes either as a subprotocol too.
- **Keys:** the master key, or a per-user key.
- **Tokens:** a short-lived token from `POST /v1/auth/grant`.

**WebSocket compression.** Mauna's sockets (`/v1/listen`, `/v1/speak` and `/v1/realtime`) take none: a client that offers `permessage-deflate` gets a socket without it. Node's built-in WebSocket sometimes dropped a compressed message that came with the close.

**Pre-recorded transcription: `POST /v1/listen`.**
- **The body** is the audio: a WAV file, or raw `linear16` with `encoding`, `sample_rate` and `channels`.
- **Compressed audio** (MP3, FLAC, and Opus or Vorbis in Ogg or WebM), and a WAV holding μ-law or A-law, is decoded by the Fornax4j server Mauna runs in: the one `mauna` embeds, or the `fornax server` it is a plugin of. The server decodes in a confined worker process, on Linux with Landlock (kernel 6.7 or later). An hour of audio at most; a longer one is a 413.
- **Elsewhere these are a 415**, as is any format Mauna recognises but doesn't read (MP4/M4A, AAC, AIFF), and an `encoding` other than `linear16`. Elsewhere means on macOS or Windows, on Linux before kernel 6.7, or with `mauna` over a remote server (`FORNAX_SERVER`). The 415 says what is read. Deepgram's SDKs raise their base API error for a 415, not their bad-request one: catch the base class.
- **Parameters:** `model`, `language`, `detect_language`, `punctuate`, `smart_format`, `paragraphs` and `replace`.
- **`language`** goes to a model that takes one. A model that detects the language itself gets none, rather than refusing a request that names one out of habit.
- **No `language`** means English, as it does for Deepgram's models, when the request names a Deepgram model (`model=nova-3`) or none: the local model is asked for `en` rather than left to detect, which can hear English as another language. A local model named by its id keeps its own default, which is to detect. `detect_language=true` and `language=multi` detect. The answer names `detected_language` only when `detect_language=true` asked for it, as Deepgram's does. The listen socket does the same.
- **The answer** is Deepgram's: `metadata`, and `results.channels[].alternatives[]` with `transcript`, `confidence` and `words`, plus `paragraphs` when asked for. Confidences are 1.0 for now: the local models don't report them.

**Live transcription: the `/v1/listen` WebSocket.**
- **Audio in:** `linear16` audio frames.
- **Messages in:** `KeepAlive`, `Finalize` and `CloseStream`.
- **Messages out:** `Results` (interim and final, with `is_final`, `speech_final` and `from_finalize`), `SpeechStarted` (with `vad_events`), `UtteranceEnd` (with `utterance_end_ms`), an `Error` for a message it can't read, and a closing `Metadata`; and Mauna's own `FallingBehind` and `CaughtUp` (with `lag_events`, below).
- **An idle socket:** one that sends no audio and no message for 10 seconds is closed with 1011 and Deepgram's own reason, as Deepgram closes it. Send `KeepAlive` to hold it open.
- **Parameters:** those of pre-recorded transcription, plus `keyterm`, `keywords`, `interim_results`, `endpointing`, `utterance_end_ms` and `vad_events`; and Mauna's own `stray_words` and `lag_events` (below).
- **The engine** is Fornax4j's live transcription, for a model whose Fornax4j engine transcribes live. A model that doesn't, or a remote Fornax4j server, which has no live transcription yet, closes the socket with 1011 and a reason that says so. A stream that fails part-way (the model fails, or it falls too far behind the audio) closes it with 1011 too. Times in `Results`, `SpeechStarted` and `UtteranceEnd` are seconds of audio sent, whatever the pace it is sent at.
- **`keyterm` and `keywords`** are the model's vocabulary, a hint it may follow: each `keyterm`, then each `keywords` term without its `:intensifier` (one of zero or less, asking for a word to be heard less, is left out). Fornax4j takes 500 characters of vocabulary in all: the first terms that fit are used, in the order sent, and the rest left out rather than the stream refused.
- **`lag_events=true`**, Mauna's own, says when transcription can't keep up, as when another job has the GPU, so an app can show that listening is slow rather than show nothing. Transcription is behind when something the engine owes comes 3 s or more after it was due, or hasn't come 3 s after: while speech is under way with `interim_results`, the next interim result (one comes for each 400 ms of speech); once speech ends, the final that `endpointing`'s silence brings; and the results of a `Finalize` or `CloseStream`. A long `endpointing`, or a `Finalize` long after the speech, is not behind. Then Mauna sends `FallingBehind`, once: `{"type": "FallingBehind", "behind_seconds": 3.4, "message": "..."}`, with words an app may show. Once it is back within 1 s, it sends `{"type": "CaughtUp"}`. A client that sends audio faster than real time is behind as soon as the engine can't keep up with it. Deepgram's clients never ask for these, so they never get them. With or without the parameter, the server's log warns when a stream falls behind and says when it catches up, and the stream's summary counts how often and by how much. On `/v1/realtime`, which has no such event in OpenAI's protocol, only the log says it.
- **`endpointing`** is the silence that ends speech, giving `speech_final`. `endpointing=false` turns it off: finals then come at `Finalize`, `CloseStream`, or once 30 s of speech fill the model's window.

**Streamed speech: the `/v1/speak` WebSocket.**
- **Messages in:** `Speak`, `Flush`, `Clear` and `Close`. Mauna also takes its own `StartWorking`, `StopWorking` and `AddWorkingSound`, which play a sound while a voice agent is busy ([Working sounds](working-sounds.md)), and `EndAfterSpeech` and `CancelEnd`, which end a conversation once its goodbye has played ([Ending a call](ending-a-call.md)); Deepgram's clients never send them.
- **`Close`** speaks what is left before the socket closes (1000), as Deepgram does: the audio of each flush waiting or being spoken, and its `Flushed`, then the audio of any text never flushed, with no `Flushed`. Messages after it are ignored. A client that wants to stop at once closes the socket itself, or sends `Clear` first.
- **Messages out:** an opening `Metadata`, `linear16` audio, `Flushed`, `Cleared` and `Warning`; and, to Mauna's own messages, `ConversationEnded` and `EndCancelled`. A flush's audio comes a sentence at a time, each as soon as it is spoken (a long first sentence cut at a clause, so it starts sooner); after `Cleared`, none of the cleared speech's audio comes.
- **Parameters:** `model`, `encoding` (`linear16`), `sample_rate` (8000 to 48000: the model's speech is resampled to it), `speed` and `container` (`none`).
- **`speed`** is 0.7 to 1.5, ends included, Deepgram's range for aura-2, on the socket and `POST /v1/speak` alike. Any other number is refused at the handshake with Deepgram's own 400: `Bad Request`, `'speed' must be within documented range.`; one that isn't a number, with its `INVALID_QUERY_PARAMETER`, `Failed to deserialize query parameters: invalid float literal`. Deepgram neither clamps nor ignores it, so a client passing a speed through gets the same refusal from both. With no `speed`, the server's `MAUNA_SPEAK_SPEED` is used, or the model's own pace. Kokoro paces itself to a speed; any other voice speaks at its own pace and is stretched to it, keeping its pitch. An empty `speed=` is taken as not asked, as any empty parameter is; Deepgram's answer to one wasn't recorded.
- **Model choice:** set `model` to a local voice, as `model=<model>-<voice>`, such as `kokoro-af_heart`; a local model's id alone gets its default voice, and no `model` gets the configured model and voice. Any other `model` is refused with a 400 that names the voices on offer, Deepgram's voice names (`aura-2-thalia-en`) among them: Mauna serves its local voices by their own ids. The opening `Metadata`'s `model_name` and `model_uuid` name the local model that speaks (`kokoro`), not the voice, as `POST /v1/speak`'s `dg-model-name` and `dg-model-uuid` do.
- **An idle socket** stays open 20 minutes with no message, as Deepgram's did when measured, so a client can open it before its reply is written. Its protocol has no `KeepAlive`.

**Speech: `POST /v1/speak`.**
- **The body** is `{"text": "..."}`: up to 2000 characters. That limit, and the speak socket's on the text it holds, are what bound a reply's length: a few minutes of speech at most. There is no separate cap on the audio's duration.
- **The answer** is the text spoken, as `linear16` in a WAV file (`audio/wav`), or raw with `container=none` (`audio/l16`), with Deepgram's `dg-model-name`, `dg-model-uuid`, `dg-char-count` and `dg-request-id` headers.
- **Pronunciation:** on the socket and `POST /v1/speak` alike, the words set in `MAUNA_SPEAK_PRONOUNCE` (`Mauna` by default) are given to the voice in their spelling; `dg-char-count` and the usage counts are of the text as sent.
- **Parameters:** `model`, `encoding` (`linear16`), `container` (`wav` or `none`), `sample_rate` (8000 to 48000) and `speed` (0.7 to 1.5, as on the socket). The model is chosen as the speak socket chooses it.

**Working sounds: `GET /v1/speak/working`.** Mauna's own, not Deepgram's: a clip of a working sound, for a client that stitches its audio itself ([Working sounds](working-sounds.md)).

**Models: `GET /v1/models`.** For any valid key or token, as the list of projects is.
- **`stt`:** each local model that transcribes, its `name`, `canonical_name` and `architecture` all its id, which is what `model=` takes.
- **`tts`:** each voice of each local model that speaks: `name` the voice's id, `canonical_name` the `<model>-<voice>` id that `model=` takes, `architecture` the model, `languages` the voice's language and `metadata.tags` `feminine` or `masculine`, where the model says. A model that doesn't list its voices has one entry, by its id.
  - **`metadata.display_name`:** the voice's readable name, for a voice picker, given where the voice id says it, as Deepgram gives it for some voices. A Kokoro-style id (a language letter, `f` or `m`, `_`, then the name in lower case, its words parted by `_`) gives its name with each word capitalised: `af_heart` is `Heart`, `bm_george` is `George`. Any other id has no `display_name`, rather than the id again. Send `canonical_name` back as `model=`, not the display name.
  - **`metadata.accent`:** what the voice's language says, for English only: `en-US` American, `en-GB` British, `en-AU` Australian, `en-IN` Indian. Other languages, and voices with no language, have none, rather than a guessed one.
  - `metadata`'s keys are in Deepgram's order (`accent`, `display_name`, `tags`), then Mauna's own `loaded`.
- **`metadata.loaded`,** on every `stt` and `tts` entry, is Mauna's own: whether the model is in memory now. On a Fornax4j server that loads models only when told to, a request to a model not loaded is refused with a 409 (`err_code` `MODEL_NOT_LOADED`) that names the model, how to load it and the memory it needs (a socket closes with 1011 and the same words, the memory left out where its 123-byte close reason can't hold it whole), so a client can leave those models out or mark them. Elsewhere a request loads the model first, and takes longer. Deepgram's clients ignore the key.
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
- **Words with no speech behind them.** Whisper writes a word or two (`You`, `Thank you.`) for a hum, a breath or a click its voice detector lets through, and a voice agent would answer them. Mauna sends such a final empty: a final that is only sound tags (`*Gunshot*`, `[Music]`, `(coughs)`), or one of one or two words that either lie over a steady sound (a hum or a fan: the sound's spectrum under the words changes by less than 2 dB from one 20 ms frame to the next, where speech changes by 4 or more) or none of which the model was at least 0.35 sure of over at least 100 ms of audio. Its `start`, `duration` and `speech_final` stay as they were. Interim `Results` before it are sent as they come, so a client that shows them may show the words briefly; but with endpointing on, only words a final kept count toward `UtteranceEnd`, so none follows for them, and an interim's words hold back an `UtteranceEnd` until their final comes. With `endpointing=false`, when no final need come at the end of speech, interim words count as they always did. A real one-word answer (`Yes.`, `Okay.`, `Hi.`) passes, over a hum too. `stray_words=keep`, Mauna's own parameter, sends them as the model gave them; `stray_words=empty` is the default. The stream's summary in the log counts the finals sent empty. On `/v1/realtime` such a turn completes with an empty `transcript`, after any `delta`s its partials sent.
- **The `message` of a listen socket's `Error`.** Deepgram echoes the whole message it couldn't read. Mauna echoes the first 32 characters, so an error can't be made to carry much of a client's text back.

## Realtime transcription: the `/v1/realtime` WebSocket

`/v1/realtime` is compatible with OpenAI's Realtime API as a transcription session: speech in, its transcript out, turn by turn, with the same events. It is served by Mauna's own models, as `/v1/listen` is; nothing is sent to OpenAI. A client written for OpenAI's API changes its base URL and its key.

It is built from OpenAI's published API reference, and `./gradlew compatTest` runs OpenAI's own SDKs against it: the Python SDK, `openai` 3.72.0, and the JavaScript SDK, `openai` 7.77.0, each through its realtime WebSocket client (`client.realtime.connect` in Python, `OpenAIRealtimeWS` in JavaScript), opened with `intent=transcription` and the key as Bearer. Each script reads `session.created`; sends `session.update` (24 kHz PCM, `turn_detection: null`) and reads `session.updated`; appends a second of audio, commits, and reads `input_audio_buffer.committed`, the transcription `delta`s and `completed` with the transcript and its `usage`; sends an event Mauna doesn't know, and `response.create`, and reads an `error` for each with the socket still open; and mints a client secret with the SDK's `client_secrets.create`, reads its `value`, `expires_at` and `session`, and opens a session with it. The Python script validates every event strictly against the SDK's own model for it (the SDK itself builds events without validating them); the JavaScript SDK's event types are checked only when an app is compiled, so its script checks each field those types require. The JavaScript SDK makes a realtime URL `wss:` unless its base URL is `ws:` itself, so its script gives the realtime client a `ws:` base URL for Mauna on plain HTTP; behind TLS, an `https:` base URL is all a client needs.

**Authentication.**
- **`Authorization: Bearer <key or token>`**, as on every route: a key, or a short-lived token.
- **In a browser**, which can't set headers on a WebSocket, OpenAI's subprotocols: `realtime, openai-insecure-api-key.<token>`. Only a short-lived token is taken there, never a key: the page holds it where anyone using the page can read it, as the name warns. A key there is refused with 401. The handshake accepts `realtime` back, as a browser needs.
- **Short-lived tokens:** `POST /v1/realtime/client_secrets` mints one as `POST /v1/auth/grant` does, under the same rules (a key mints; a token can't mint another), answered in OpenAI's shape: `value` (the token), `expires_at` (Unix seconds) and `session`, the session its optional body's `session` describes, as `session.created` would show it. Its life is `expires_after.seconds`, 1 to 3600, 30 by default, as `ttl_seconds` is for a grant. A body Mauna can't serve (another session type, a format or rate OpenAI doesn't take, a model that isn't here) is refused with a 400.
- **Keys, socket limits and usage** are those of `/v1/listen`: a key needs the `listen` scope, its sockets count against the same limit, and its audio is counted as hours transcribed, under the endpoint `realtime`.

**The session.** Every `/v1/realtime` socket is a transcription session, whatever its `intent`; its `model` query parameter, OpenAI's conversation model, is ignored. A `session.update` whose `session.type` is anything but `transcription` gets an `error` (`unsupported_session_type`), and the socket stays open.

**Client events.**

| Event | Here |
|---|---|
| `session.update` | Answered with `session.updated`, showing the whole session. Fields it doesn't send keep their values. The GA fields under `session.audio.input` are read, and the beta's at the session's top level too (`input_audio_format`, `input_audio_transcription`, `turn_detection`, `input_audio_noise_reduction`); where both are sent, the GA one wins. `transcription_session.update`, the beta's name for it, is taken the same way. |
| `input_audio_buffer.append` | `audio` is base64, in the session's format: PCM (16-bit little-endian, mono, 24 kHz), up to about 32 s of it in one event, or G.711 μ-law or A-law (one byte a sample, mono, 8 kHz), up to about 196 s (2 MiB of base64 either way; see Known differences). The first one starts transcribing. |
| `input_audio_buffer.commit` | Ends the turn now: its transcript is everything heard since the last turn ended. With nothing to commit, an `error` (`input_audio_buffer_commit_empty`). |
| `input_audio_buffer.clear` | Drops the turn under way: what the stream had made of it is discarded, and `input_audio_buffer.cleared` follows. |
| Anything else | An `error` (`invalid_request_error`) with the event's `event_id`, and the socket stays open: conversation and response events among them. A binary message gets an `error` too: the protocol is JSON text. |

**Session settings.**
- **`audio.input.format`:** `{"type": "audio/pcm", "rate": 24000}`, the default, or G.711 at 8 kHz, as telephony sends it: `{"type": "audio/pcmu"}` (μ-law) or `{"type": "audio/pcma"}` (A-law), `g711_ulaw` and `g711_alaw` in the beta's `input_audio_format`. Each format has one rate, as OpenAI's do: a `rate` other than 24000 for PCM, or 8000 for G.711, gets an `error` (`invalid_value`, param `session.audio.input.format.rate`). The session shows G.711 formats with no `rate`, as OpenAI does.
- **`audio.input.transcription.model`:** OpenAI's names (`gpt-4o-transcribe`, `gpt-4o-mini-transcribe`, `whisper-1`, and any `gpt-4o…-transcribe…`) mean the configured model (`MAUNA_LISTEN_MODEL`), as `nova-3` does on `/v1/listen`. A local model's id is used as given. Any other name gets an `error` that lists the local models. The session shows the name as sent.
- **`language`** goes to the model without its region (`en-US` is `en`). With none, the model detects the language.
- **`prompt`** is the model's vocabulary, as `keyterm` is on `/v1/listen`: its words, in order, each once, as many as fit 500 characters.
- **`turn_detection`:** `server_vad` (the default) ends a turn after `silence_duration_ms` of silence, 500 by default. `semantic_vad` is taken as `server_vad` with 500 ms. `null` is manual turns: a turn ends only at `input_audio_buffer.commit`.
- **Accepted and ignored:** `noise_reduction`, `semantic_vad`'s `eagerness`, and `server_vad`'s `threshold` and `prefix_padding_ms`. They are shown back as sent.
- **Once audio has started,** the format, transcription and turn detection can't change: an update that changes them gets an `error` (`session_update_after_audio`) and changes nothing. Noise reduction may still change.

**Server events.** Each has an `event_id` of its own.

| Event | When |
|---|---|
| `session.created` | As the socket opens: the session's `id`, `type: "transcription"`, `object: "realtime.transcription_session"`, `audio.input` and `include: null`. |
| `session.updated` | After each update taken. |
| `input_audio_buffer.speech_started` | The model heard speech start (with turn detection on): `audio_start_ms`, `item_id`. |
| `conversation.item.input_audio_transcription.delta` | Text as it is heard: `item_id`, `content_index: 0`, `delta`. |
| `input_audio_buffer.speech_stopped` | The turn ended on silence: `audio_end_ms`, where the speech stopped, and `item_id`. |
| `input_audio_buffer.committed` | The turn ended: `previous_item_id`, `item_id`. |
| `conversation.item.input_audio_transcription.completed` | The turn's whole transcript: `item_id`, `content_index: 0`, `transcript`, `usage` (`{"type": "duration", "seconds": …}`). |
| `input_audio_buffer.cleared` | After a clear. |
| `conversation.item.input_audio_transcription.failed`, then `error` | The model failed: the item under way fails, and the socket closes with 1011. A model that can't transcribe live sends `error` and closes the same way at the first audio. |
| `error` | `error: {type, code, message, param, event_id}`, the last the client's event it answers. |

Times in `audio_start_ms` and `audio_end_ms` are milliseconds of audio sent, whatever the pace it is sent at, and whatever the format's rate; so is `usage`'s `seconds`. Each turn is an item, with an id of its own.

**Deltas only add.** Mauna's models revise their guesses as they hear more, and most often rewrite their last words: a full stop on speech that goes on, a misheard word, or a word or two made up at the end. OpenAI's deltas only ever add text, so a delta sends only the words two guesses in a row agree on. A word (in Chinese, Japanese, Thai and other scripts with no spaces between words, a character) goes out one guess after it is first heard, about 400 ms when the model keeps up, and the words a guess is still changing wait. A turn's last words come with its final. A word two guesses agreed on can still change later; the delta that sent it stays as it was. A final can come part way through an item: when a long turn fills the model's 30 s window before it ends, and with VAD on when one comes while no speech is under way. Its words are fixed, and the deltas go on from them. What they sent can't be taken back, so they can differ from the transcript in four ways: a word or punctuation a final changed; a word or two sent before a hum's final was sent empty; a word sent twice when a window's final rewrote words already sent; and in a script with no spaces between words, the space the transcript puts after a window's final, when the deltas had sent past it. `completed` always has the whole transcript, which is the one to keep.

**Known differences.**
- **`client_secrets` doesn't keep the session.** OpenAI's secret carries the session it was minted with. Mauna's token is the same as a grant's: the socket starts from the defaults, and the client sends its `session.update` there.
- **Idle sockets.** A socket that has started transcribing and sends no event for 10 minutes is closed with 1011 (`no audio or event within the timeout`); one that hasn't started, after 10 minutes and 5 seconds with no traffic. That leaves a push-to-talk client (`turn_detection: null`) minutes between turns, while a socket left behind still gives back its stream.
- **Event size.** OpenAI allows 15 MiB of audio in one `input_audio_buffer.append`. Mauna takes up to about 32 s of PCM in one, or 196 s of G.711 (2 MiB of base64, 1.5 MiB of audio), which live clients, sending a fraction of a second per event, stay far under; a larger message closes the socket with 1009 (message too big), and none of its audio is transcribed. The limit keeps the memory each socket holds while it reads an append small. Any other event is at most 64 KiB, as a control message on the listen socket is, or it gets an `error` (`event_too_large`).
- **`usage`** is the turn's audio in seconds. OpenAI's token counts aren't given.
- **No logprobs**, and `include` is always null.

## Not supported yet

| What | Issue |
|---|---|
| Realtime speech to speech: conversations and responses | #2 |

## Not planned

- **Audio intelligence:** summaries, topics, intents and sentiment.
- **Diarisation and redaction.**
- **Callbacks.**
- **Fetching audio from a URL:** Mauna takes the audio itself.
- **The Voice Agent API.**
- **Flux (`/v2/listen`).**
- **Billing, members and invitations.**
