# Bench results

Newest first. Made by bench/run.sh, on clips from bench/MakeClips.java: synthetic speech (Kokoro), so these time
the models and don't rank their accuracy; Kokoro's Spanish, French and Italian are themselves misspoken in places.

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

