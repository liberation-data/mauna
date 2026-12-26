# The Fornax4j streaming API Mauna builds on

Mauna's live speech to text and text to speech sit on two Fornax4j library features:
[fornax4j#679](https://github.com/liberation-data/fornax4j/issues/679) (streaming transcription) and
[fornax4j#680](https://github.com/liberation-data/fornax4j/issues/680) (streamed speech). This page records their shape,
and how Mauna maps Deepgram's listen and speak messages onto it.

Both follow Fornax4j's existing style: events go to a `Consumer` callback, and work started off the calling thread is a
`CompletableFuture` that cancels the work when it is cancelled (as `Chat.chatAsync` does).

## Listen: `Transcriber.listen`

```java
TranscriptionStream listen(ListenOptions options, Consumer<ListenEvent> onEvent);

interface TranscriptionStream extends AutoCloseable {
    void feed(float[] samples);          // at options.sampleRate; buffered, never blocks
    CompletableFuture<Void> finish();    // decode what's buffered now, as a Final
    void close();                        // cancel; no event comes after close() returns
}

record ListenOptions(
    int sampleRate,
    String language,                     // null: detect
    List<String> vocabulary,             // biases recognition toward these terms
    Integer endpointingMs,               // silence that ends speech; null: no voice-activity Finals
    boolean interim)                     // send Partials
```

Events, with times in seconds from the start of the stream:

| Event | Means |
|---|---|
| `SpeechStarted(at)` | Voice activity began |
| `Partial(text, start, end)` | Text so far; may still change |
| `Final(transcription, start, end, endOfSpeech)` | Text that won't change. `endOfSpeech` is true when the endpointer heard the speaker stop |
| `SpeechEnded(at)` | Voice activity stopped (raw, from the voice-activity detector) |
| `Failed(error)` | The stream failed (the model, or falling too far behind); its last event, and its `finish()`es fail |

Behaviour:

- **Order and threads.** Events arrive in order, on one thread per stream. The callback should return quickly.
  `finish()`'s future completes on that thread, so the callback must not wait for it. `close()` from the callback
  returns at once; from another thread it waits for a callback under way. Mauna's callback only queues the event for
  the socket's session and returns, and the session closes the stream from its own thread, so neither waits on the
  other.
- **Falling behind.** If decoding falls behind the audio, Partials coalesce (the latest wins). Finals are never dropped.
- **`finish()`** completes after the last Final it causes.
- **Endpointing** uses the Silero voice-activity detector already in Fornax4j's catalogue. With `endpointingMs` null,
  Finals come only from `finish()`, or when an utterance fills the engine's window (30 s for Whisper), which bounds
  memory.
- **Memory.** A stream holds its share of Fornax4j's memory budget for its whole life.
- **Confidence.** `Transcription.Word` gains a nullable `probability`. Whisper gives one per word; Qwen3-ASR gives none.
  An utterance's confidence is the mean of its words', or null.
- **Engines.** First Whisper, re-decoding a sliding window, with Silero endpointing; Partials perhaps every 300–500 ms.
  Qwen3-ASR's streaming mode follows behind the same API.

## Speak: `Speaker.speakAsync`

```java
CompletableFuture<Void> speakAsync(String text, String voice, float speed, int sampleRate,
                                   Consumer<SpeechChunk> onChunk);

record SpeechChunk(float[] samples, int sampleRate, String text)   // text: the sentence or piece it speaks
```

- **Pieces.** The text is split at sentence ends, and a first sentence over 60 characters also at its first clause at
  least 15 characters in, so the first audio comes quickly.
- **Failures.** A call Fornax4j refuses (blank or overlong text, a speed or rate out of range) throws before anything is
  spoken; a failure part-way fails the future with the exception itself. Mauna tells both as it tells `speak`'s, and an
  exception its own callback throws fails the call as it is.
- **Rate.** `sampleRate` is the rate wanted out; 0 means the model's own. The engine resamples each chunk. Kokoro's own
  rate is 24 kHz.
- **Cancel.** `cancel(true)` on the future: no `onChunk` call comes after it returns. The engine stops at its next piece
  boundary, and any work in flight is dropped.

## Inside a Fornax4j server: the plugin SPI

Mauna runs inside a Fornax4j server as a plugin, sharing its loaded models and memory budget, or on its own with the
same code ([fornax4j-plugin.md](fornax4j-plugin.md) says how to run it). The plugin SPI is
[fornax4j#681](https://github.com/liberation-data/fornax4j/issues/681); the shape agreed:

- **Lifecycle.** `start(PluginContext)` and `stop()`. `stop()` runs before the model pool closes, within a deadline (10 s
  by default). A plugin that throws in `start()` stops the server from starting, naming the plugin.
- **`ctx.fornax()`**: an in-process `Fornax` over the server's own pool, the same objects `Fornax.open()` gives:
  `transcriber(id)`, `speaker(id)`, and `models()` for the model list and capabilities. The server owns it; a plugin
  doesn't close it.
- **`ctx.config()`**: the plugin's own section, read-only. **`ctx.log()`**: a `System.Logger` named for the plugin.
- **`ctx.auth().accepts(key)`**: checks a key against the server's keys, live and in constant time. Mauna treats a
  server key as its master key, so the operator configures one key.
- **`ctx.listenAddress()`**: where the plugin's own listener binds, loopback by default. The server won't start a plugin
  set to any other address unless the operator has set a key for it.
- **Packaging.** One jar, pinned by SHA-256 in the server's config, in its own classloader that sees only the JDK and
  `fornax-api`. Mauna's shaded jar bundles Jetty but must not bundle `fornax-api`; the loader refuses a jar that does.
- **Discovery.** The server's `/health` and info list plugins as `{name, version, url}`.

## From a remote Fornax4j server

Called through a `RemoteServer`, `listen` throws `UnsupportedByServerException` until the server has a streaming
route; `speakAsync` streams through the server's own (`stream_format: "sse"`). Mauna runs them in-process.

## How Mauna maps Deepgram's messages

### Listen socket

| Deepgram | Mauna |
|---|---|
| Binary audio frames (`encoding=linear16`, `sample_rate`, `channels=1`) | Decoded to float samples, `feed` |
| `language=<code>` | `ListenOptions.language`; absent means English for a Deepgram model name or none, detect for a local model named by its id; `multi` and `detect_language=true` detect |
| `interim_results=true` | `ListenOptions.interim` |
| `endpointing=<ms>` | `ListenOptions.endpointingMs`, held to Fornax4j's 100 to 10000 ms; `endpointing=false` is null |
| `keyterm=<term>`, `keywords=<term>:<n>` | `ListenOptions.vocabulary`: the first terms that fit its 500 characters |
| `utterance_end_ms=<ms>` | Mauna's own, timed in audio: sends `UtteranceEnd` once the audio fed runs that long past the last word heard: with endpointing on, the last word a final kept, with no interim's words still awaiting their final; with it off, interims' words count too |
| `replace=<find>:<replace>` | Applied by Mauna to the text of each `Results` |
| `punctuate`, `smart_format` | Mauna's text formatting (the models already punctuate) |
| `KeepAlive` | Mauna resets the socket's idle timer |
| `Finalize` | `finish()`; the `Results` it causes carry `from_finalize: true` |
| `CloseStream` | `finish()`, then the final `Metadata`, then the socket closes |
| `SpeechStarted` event | Sent as `SpeechStarted` when `vad_events=true` |
| `Partial` event | `Results` with `is_final: false` |
| `Final` event | `Results` with `is_final: true`, and `speech_final` = `endOfSpeech`; empty if its words have no speech behind them, unless `stray_words=keep` |
| `SpeechEnded` event | Checks whether `UtteranceEnd` is due |
| `Failed` event | The socket closes with 1011 |
| Missing confidence | 1.0 |
| `model=<id>` | Mapped to a local transcription model by Mauna's configuration |

Clients rely on `speech_final` as the fast path, arriving about `endpointing` after the speaker stops, with
`UtteranceEnd` as the backstop. That's why endpointing runs on real voice activity rather than on gaps in the text.

### Speak socket

| Deepgram | Mauna |
|---|---|
| `Speak` (text, possibly in pieces) | Appended to the socket's pending text |
| `Flush` | `speakAsync` on the pending text, each chunk sent as it is spoken; `Flushed` is sent once the last chunk's audio is written. Text over the speaker's limit (4096 characters for `Speaker.speak`) is split at sentence ends into calls made one after another |
| `Clear` | Cancels the call in flight (no audio of it comes after), drops pending text, sends `Cleared` |
| `Close` | Speaks what is left, as Deepgram does: waiting flushes (each answered with `Flushed`), then unflushed text (no `Flushed`); then closes |
| `StartWorking`, `StopWorking` (Mauna's own) | A working sound between replies, sent paced as audio; `WorkingStarted` (with its `sound`) comes just before its first frame and `WorkingStopped` just before the first frame that isn't the sound alone, so the frames between are the sound and nothing else ([Working sounds](working-sounds.md)) |
| `encoding=linear16`, `sample_rate` | Chunks as 16-bit PCM at `sampleRate` |
| `speed` | `speakAsync`'s `speed` |
| `model=<id>` | A local speech model's id, or one of its voices as `<model>-<voice>`; absent, Mauna's configured model and voice |

Clients wait for `Flushed` before sending the next piece of text, so Mauna must always send it.
