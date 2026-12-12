# Bench results

Newest first. Made by bench/run.sh, on clips from bench/MakeClips.java: synthetic speech (Kokoro), so these time
the models and don't rank their accuracy; Kokoro's Spanish, French and Italian are themselves misspoken in places.

## 2026-12-12T00:31Z: kokoro, vulkan, streamed speech

Mauna 0.1.0-SNAPSHOT, Fornax4j 0.3.15-SNAPSHOT (main at 2e54c5c7, `Speaker.speakAsync`): Kokoro, voice af_heart.
CPU: AMD RYZEN AI MAX+ 395 w/ Radeon 8060S. GPU: Radeon 8060S (Strix Halo), Vulkan. Load 9.23 before, 7.71 after
(other work on the CPU, so not a quiet timing). A client of its own on the speak socket, `encoding=linear16`,
`sample_rate=24000`: each sentence sent as Speak then Flush, twice over, then the three as one paragraph; two runs
of a fresh connection on a loaded model. First audio: Flush sent to the first audio byte received. Wall: Flush sent to
Flushed. Real-time factor: wall over the audio's length.

| text | chars | audio s | first audio ms | wall s | real-time factor |
|---|---|---|---|---|---|
| one sentence | 46 | 2.98 | 182 to 186 (851 on the first call after the load) | 0.18 to 0.19 | 0.061 to 0.063 |
| one sentence | 89 | 5.65 | 178 to 182 | 0.34 to 0.36 | 0.061 to 0.064 |
| one sentence | 73 | 4.90 | 292 to 341 | 0.29 to 0.34 | 0.060 to 0.070 |
| the three, one Flush | 208 | 13.10 | 180 to 228 | 0.80 to 0.88 | 0.061 to 0.067 |

Fornax4j speaks a sentence at a time, and cuts a first sentence over 60 characters at its first clause (a comma,
semicolon or colon) at least 15 characters in. So the paragraph's first audio comes a quarter of the way through, and
the 89-character sentence's (cut at "ten,") about half way; the 46-character sentence, and the 73-character one, which
has no clause to cut at, are one piece each, their first audio coming with all of it. Mauna's `/v1/stats` agrees:
`first_audio` p50 182 ms over 16 flushes (the two cut short by Clear included), `rtf` p50 0.061. Clear sent after a
paragraph's first audio: Cleared, no audio after it, no Flushed.

## 2026-12-11T03:47Z: whisper-base.en, vulkan, live stream

Mauna 0.1.0-SNAPSHOT, Fornax4j 0.3.14-SNAPSHOT (main at c0425bee): Whisper base.en (ggml) with Silero VAD v6.2.0.
CPU: AMD RYZEN AI MAX+ 395 w/ Radeon 8060S. GPU: Radeon 8060S (Strix Halo), Vulkan. Load before: 4.46 5.04 5.24; 4.90 to 5.81
during (other jobs on the CPU, so not a quiet timing). The clips sent to the listen socket in real time, 20 ms frames
of linear16 at 16 kHz, with 0.5 s of silence before and 2 s after, then Finalize and CloseStream; `endpointing=300`,
`utterance_end_ms=1000`, `interim_results`, `vad_events`. Times are the client's, a streaming client of its own (bench/run.sh
doesn't stream). Partial lag: the first word's audio
sent to the first partial. End of speech: the last loud 20 ms frame sent to the `speech_final` Results, so it
includes the 300 ms of endpointing. The clips are MakeClips' English texts, spoken by Kokoro (af_heart) through Mauna's own
`POST /v1/speak`; en-two-turns is en-sentence, 2 s of silence, then en-paragraph.

| clip | audio s | partial lag ms | end of speech to final ms | finals | run s | heard |
|---|---|---|---|---|---|---|
| en-sentence | 5.6 | 288 (first stream) | 404 | 1 | 5.55 | Could you turn the kitchen lights down a little |
| en-paragraph | 21.7 | 129 | 402 to 470, p50 402 (6 turns) | 6 | 21.64 | I used to think the hard part of building someth |
| en-two-turns | 26.7 | 136 | 402 to 482, p50 422 (7 turns) | 7 | 26.68 | Could you turn the kitchen lights down a little |

## 2026-12-09T22:09Z: whisper-large-v3-turbo, vulkan

Mauna 0.1.0-SNAPSHOT, Fornax4j 0.3.10. CPU: AMD RYZEN AI MAX+ 395 w/ Radeon 8060S. GPU: Advanced Micro Devices, Inc. [AMD/ATI] Strix Halo [Radeon Graphics / Radeon 8050S Graphics / Radeon 8060S Graphics] (rev c1). Load before: 2.24 2.72 3.06. 5 runs a clip after one
warm-up, the language detected; times are the client's, request to answer. RTF is p50 over the clip's length.

| clip | audio s | p50 ms | p95 ms | RTF | heard |
|---|---|---|---|---|---|
| en-sentence | 3.0 | 768 | 797 | 0.252 | "Could you turn the kitchen lights down a little |
| en-paragraph | 19.1 | 1221 | 1224 | 0.064 | I used to think the hard part of building someth |
| en-long | 153.2 | 7006 | 7021 | 0.046 | I used to think the hard part of building someth |
| en-noisy | 19.1 | 1248 | 1288 | 0.065 | I used to think the hard part of building someth |
| es-paragraph | 11.2 | 1041 | 1061 | 0.093 | El tren de las ocho salió en 20 minutos de retra |
| fr-paragraph | 10.9 | 993 | 999 | 0.091 | Et marcher aux ouvres sept heures, mais les mill |
| it-paragraph | 8.9 | 959 | 967 | 0.108 | A biblioteca ci ude alle sei, ma il ciusto della |

## 2026-12-09T22:07Z: qwen3-asr-0.6b, vulkan

Mauna 0.1.0-SNAPSHOT, Fornax4j 0.3.10. CPU: AMD RYZEN AI MAX+ 395 w/ Radeon 8060S. GPU: Advanced Micro Devices, Inc. [AMD/ATI] Strix Halo [Radeon Graphics / Radeon 8050S Graphics / Radeon 8060S Graphics] (rev c1). Load before: 2.53 2.84 3.11. 5 runs a clip after one
warm-up, the language detected; times are the client's, request to answer. RTF is p50 over the clip's length.

| clip | audio s | p50 ms | p95 ms | RTF | heard |
|---|---|---|---|---|---|
| en-sentence | 3.0 | 138 | 143 | 0.045 | Could you turn the kitchen lights down a little, |
| en-paragraph | 19.1 | 567 | 577 | 0.030 | I used to think the hard part of building someth |
| en-long | 153.2 | 4451 | 4493 | 0.029 | I used to think the hard part of building someth |
| en-noisy | 19.1 | 637 | 643 | 0.033 | I used to think the hard part of building someth |
| es-paragraph | 11.2 | 499 | 506 | 0.044 | Tren de las ocho salichó en veinte minutos de re |
| fr-paragraph | 10.9 | 371 | 396 | 0.034 | Et marche au vrai sept réures, mais les meilleur |
| it-paragraph | 8.9 | 357 | 365 | 0.040 | A biblioteca ciude alle sei, ma il giusto della  |

