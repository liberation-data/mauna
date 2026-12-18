// Mauna's stray-words check (#58), against a running Mauna with a Whisper model and Kokoro:
//
//   node scripts/stray-words/check.mjs [ws://127.0.0.1:54155] [whisper-large-v3-turbo] [--noise a.wav] [--speech b.wav]
//
// Streams each noise clip in clips/ into /v1/listen in real time, as a voice agent does (endpointing 500, interim
// results), and checks that no final has words in it. Then has Kokoro say one-word answers ("Yes.", "Okay.", ...)
// through /v1/speak, streams those the same way, and checks that each is heard. Each noise clip is streamed again with
// stray_words=keep, to show what the model wrote for it. --noise adds a clip of your own (16 kHz mono PCM16) that must
// give no words, --speech one that must give exactly one final with words: a recording of your own microphone, say,
// kept out of the repository. Node 22 or later; no packages. Exits 1 if a check fails.
import { readFileSync, readdirSync } from 'node:fs'
import { basename, dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const positional = []
const ownNoise = []
const ownSpeech = []
for (let i = 2; i < process.argv.length; i++) {
    const a = process.argv[i]
    if (a === '--noise' || a === '--speech') {
        const file = process.argv[++i]
        if (!file) throw new Error(`${a} needs a WAV file`)
        ;(a === '--noise' ? ownNoise : ownSpeech).push(file)
    } else positional.push(a)
}
const base = positional[0] ?? process.env.MAUNA_WS ?? 'ws://127.0.0.1:54155'
const model = positional[1] ?? 'whisper-large-v3-turbo'
const http = base.replace(/^ws/, 'http')
const token = process.env.MAUNA_KEY ?? 'local'
const clips = join(dirname(fileURLToPath(import.meta.url)), 'clips')
const ANSWERS = ['Yes.', 'No.', 'Okay.', 'Sure.', 'Hi.']
const VOICES = ['kokoro-af_heart', 'kokoro-am_michael']

/**
 * The finals a stream of this 16 kHz mono linear16 audio gives, streamed in real time. A socket that drops (1006)
 * before the stream's Metadata is streamed once more, with a note: issue #59.
 */
async function finals(pcm, extra = {}) {
    try {
        return await stream(pcm, extra)
    } catch (e) {
        if (!/closed 1006\b/.test(e.message)) throw e
        console.log(`note: ${e.message}, before the stream's Metadata; streamed again (#59)`)
        return await stream(pcm, extra)
    }
}

function stream(pcm, extra) {
    const q = new URLSearchParams({ model, encoding: 'linear16', sample_rate: '16000', channels: '1', endpointing: '500',
        interim_results: 'true', utterance_end_ms: '1000', punctuate: 'true', smart_format: 'true', ...extra })
    return new Promise((done, fail) => {
        const got = []
        const ws = new WebSocket(`${base}/v1/listen?${q}`, ['token', token])
        ws.onmessage = (m) => {
            const j = JSON.parse(m.data)
            if (j.type === 'Results' && j.is_final) got.push(j.channel.alternatives[0].transcript)
            if (j.type === 'Metadata') finished = true   // the stream's last message: every final came before it
        }
        let finished = false
        let error = ''
        ws.onerror = (e) => { error = e.message ?? String(e.error ?? '') }   // the close follows; both are reported
        ws.onclose = (e) => {
            const how = `listen socket closed ${e.code} ${e.reason} ${error ? `(${error})` : ''}`.trimEnd()
            if (e.code === 1000) done(got)
            else if (finished) { console.log(`note: ${how}, after the stream's Metadata`); done(got) }
            else fail(new Error(how))
        }
        ws.onopen = async () => {
            for (let i = 0; i < pcm.length; i += 640) {
                ws.send(pcm.subarray(i, i + 640))
                await new Promise((r) => setTimeout(r, 20))
            }
            // a second of quiet after, so endpointing ends the turn as it would on a call
            for (let i = 0; i < 50; i++) {
                ws.send(new Uint8Array(640))
                await new Promise((r) => setTimeout(r, 20))
            }
            ws.send(JSON.stringify({ type: 'CloseStream' }))
        }
    })
}

/** A WAV file's samples, checked to be 16 kHz mono PCM16 with a plain 44-byte header. */
function wav(bytes) {
    if (bytes.readUInt32LE(24) !== 16000 || bytes.readUInt16LE(22) !== 1 || bytes.readUInt16LE(34) !== 16)
        throw new Error('not 16 kHz mono PCM16')
    return bytes.subarray(44)
}

async function speak(text, voice) {
    const r = await fetch(`${http}/v1/speak?model=${voice}&encoding=linear16&sample_rate=16000&container=wav`, {
        method: 'POST', headers: { Authorization: `Token ${token}`, 'Content-Type': 'application/json' },
        body: JSON.stringify({ text }) })
    if (!r.ok) throw new Error(`speak ${voice}: ${r.status} ${await r.text()}`)
    return wav(Buffer.from(await r.arrayBuffer()))
}

let failed = 0
const words = (fs) => fs.filter((t) => t.trim() !== '')
const noiseFiles = [...readdirSync(clips).filter((f) => f.endsWith('.wav')).sort().map((f) => join(clips, f)), ...ownNoise]
for (const file of noiseFiles) {
    const name = basename(file)
    const pcm = wav(readFileSync(file))
    const sent = words(await finals(pcm))
    const kept = words(await finals(pcm, { stray_words: 'keep' }))
    const ok = sent.length === 0
    if (!ok) failed++
    console.log(`${ok ? 'ok  ' : 'FAIL'} noise  ${name.padEnd(18)} sent ${JSON.stringify(sent)}; the model wrote ${JSON.stringify(kept)}`)
}
for (const file of ownSpeech) {
    const sent = words(await finals(wav(readFileSync(file))))
    const ok = sent.length === 1
    if (!ok) failed++
    console.log(`${ok ? 'ok  ' : 'FAIL'} speech ${basename(file).padEnd(18)} sent ${JSON.stringify(sent)}`)
}
for (const text of ANSWERS) {
    for (const voice of VOICES) {
        const sent = words(await finals(await speak(text, voice)))
        const ok = sent.length > 0
        if (!ok) failed++
        console.log(`${ok ? 'ok  ' : 'FAIL'} answer ${JSON.stringify(text).padEnd(8)} ${voice.padEnd(18)} sent ${JSON.stringify(sent)}`)
    }
}
console.log(failed ? `${failed} failed` : 'all passed')
process.exit(failed ? 1 : 0)
