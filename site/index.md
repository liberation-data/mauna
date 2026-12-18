# Mauna

Real-time voice on your own hardware.

Streaming speech recognition and synthesis with open models on your GPU. Compatible with the Deepgram API, and powered
by [Fornax4j](https://fornax4j.org).

![Golden hour over the mountains](https://liberation-data.com/mauna/hero.jpg)

Latest release Mauna 0.3.0 · Apache-2.0 · in a Fornax4j server or on its own

## Mauna in action {#watch}

[![Mauna, the explainer video](https://liberation-data.com/mauna/mauna-explainer.jpg)](https://liberation-data.com/mauna/mauna-explainer.mp4)

*The explainer video, 99 seconds, with [English captions](https://liberation-data.com/mauna/mauna-explainer.vtt).*

A sample app answers a call for a made-up hotel, all on one machine. Mauna does the speech, with Whisper
large-v3-turbo and Kokoro 82M on the GPU; the app runs the conversation with Qwen3 4B.
[Try the sample app](https://github.com/liberation-data/mauna/tree/main/examples/harbour-light).

## A speech server for open models

Mauna transcribes as people speak, and speaks while your app is still writing its reply. It detects the end of a turn,
stops a reply when the client sends `Clear`, and serves concurrent sessions.

### Real-time

**182 ms** from a reply's `Flush` to its first audio: median of 16, Kokoro 82M loaded. Single texts ran 178 to 341 ms.
[Measured](https://github.com/liberation-data/mauna/blob/main/bench/results.md) on 0.1.0 snapshots of Mauna and
Fornax4j 0.3.15, on a Radeon 8060S (Vulkan, Linux) with the CPU busy.

### Compatible

Deepgram's listen and speak APIs, tested with its Python and JavaScript SDKs. And, from 0.3.0, OpenAI's Realtime API
for transcription.

### Self-hosted

Runs offline on your own machines; audio goes nowhere else.

Scoped per-user keys, short-lived browser tokens, and per-key limits and usage.

## Change one URL. {#code}

A Deepgram client keeps its code. Mauna serves the listen and speak sockets with their control messages, from
`Finalize` to `Clear`, their REST forms, and the models, keys and usage routes.

Keys are Mauna's own, sent as on Deepgram: `Token` for a key, `Bearer` for a short-lived token. Audio is PCM (WAV or
`linear16`), so decode MP3 or Opus first, and voices go by Mauna's ids.
[Every difference](https://github.com/liberation-data/mauna/blob/main/docs/compatibility.md).

```js
// Mauna listens on this machine by default
const params = 'encoding=linear16&sample_rate=16000'
const socket = new WebSocket(
  `ws://localhost:54155/v1/listen?${params}`,
  ['bearer', sessionToken],
)
socket.onmessage = (e) => {
  const msg = JSON.parse(e.data)
  if (msg.type === 'Results') show(msg.channel.alternatives[0].transcript)
  if (msg.type === 'UtteranceEnd') send()
}
```

## Deep roots. Short paths. {#how}

Mauna adds no inference service. It runs inside a Fornax4j server, so audio reaches a model by method call, and a
model loaded for one application serves them all, on AMD, Apple Silicon or NVIDIA GPUs.

```mermaid
flowchart TB
    app["Your application<br>Browser, phone or server, on Deepgram's SDKs or plain WebSockets."]
    subgraph server["Fornax4j server: loads the models and shares GPU memory between applications"]
        mauna["Mauna<br>The voice protocols, keys, sessions and usage."]
        engines["Fornax4j engines<br>Streaming inference, in-process on the JVM."]
    end
    gpu["Your GPU<br>Vulkan, ROCm or Metal. Models stay loaded between calls."]
    app --> mauna --> engines --> gpu
```

*The layers, top to bottom. Mauna and the Fornax4j engines run inside one Fornax4j server process.*

### Two ways to run it

- **In a Fornax4j server:** add the jar to the server's plugins file. Mauna uses its models, on a port of its own.
  [Plugin guide](https://github.com/liberation-data/mauna/blob/main/docs/fornax4j-plugin.md).
- **On its own:** `mauna` starts a Fornax4j server with Mauna inside, and downloads only the models you name.

## Models {#models}

| Model | Does | Licence |
|---|---|---|
| Whisper | Speech to text, live and pre-recorded | MIT |
| Qwen3-ASR | Speech to text, pre-recorded | Apache-2.0 |
| Kokoro | Text to speech: 54 voices, 28 of them English | Apache-2.0 |

### Platforms

Fornax4j is tested nightly on AMD (Vulkan, ROCm) and Apple Silicon (Metal). NVIDIA runs through Vulkan, with tested
CUDA coming; Windows isn't tested yet.

## Speak to the mountain. {#start}

Build with JDK 25 and start Mauna with a model to listen and one to speak (about 420 MB, downloaded on the first run).
Then point your client's base URL at `localhost:54155`.

```sh
git clone https://github.com/liberation-data/mauna && cd mauna
./gradlew installDist
MAUNA_LISTEN_MODEL=whisper-base.en MAUNA_SPEAK_MODEL=kokoro \
  build/install/mauna/bin/mauna
```

[Read the docs](https://github.com/liberation-data/mauna#readme) ·
[Download the docs](https://github.com/liberation-data/mauna/releases/download/v0.3.0/mauna-docs-0.3.0.zip) ·
[Mauna on GitHub](https://github.com/liberation-data/mauna)

Mauna 0.3.0's docs as Markdown, for an assistant: a zip, or
[one file](https://github.com/liberation-data/mauna/releases/download/v0.3.0/mauna-docs-0.3.0.md)
([SHA-256](https://github.com/liberation-data/mauna/releases/tag/v0.3.0)). Also as
[llms.txt](https://liberation-data.com/mauna/llms.txt) and
[llms-full.txt](https://liberation-data.com/mauna/llms-full.txt), and the latest as
[docs.zip](https://liberation-data.com/mauna/docs.zip).

Mauna is not affiliated with Deepgram; Deepgram is a trademark of its owner.
