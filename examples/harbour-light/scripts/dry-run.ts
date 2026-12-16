// A dry run of the demo with no one at the microphone: a headless Chromium at phone size plays the guest's five
// lines into the app as its microphone, records the screen and everything said (both voices), and muxes them into
// an MP4. It cuts in on the first reply as the Presidential Suite is offered, timed by the app's cues.
//
// Start the server (README), then the app with cues on, then this:
//
//   VITE_CUES=1 CUES_FILE=/tmp/harbour-cues.jsonl npm run dev
//   CUES_FILE=/tmp/harbour-cues.jsonl LINES=1.wav,2.wav,3.wav,4.wav,5.wav OUT=/tmp/dry-run.mp4 \
//     CHROMIUM=/path/to/chrome npm run dry-run
//
// LINES are the guest's lines, in the script's order, as WAV files. COLOR_SCHEME is light (default) or dark. SPEED
// is the voice's pace the app was started with (VITE_SPEED, 1.15 by default). The clip is muxed with ffmpeg, which
// must be on the PATH.

import { execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { chromium } from 'playwright-core'
import type { Page } from 'playwright-core'
import type { Cue } from '../src/cues.ts'

const APP = process.env.APP_URL ?? 'http://localhost:5173'
const MAUNA = process.env.MAUNA_URL ?? 'http://localhost:54155'
const VOICE = process.env.VOICE ?? 'kokoro-af_heart'
/** The voice's pace, as the app was started with (VITE_SPEED); the app's default is 1.15. */
const SPEED = Number(process.env.SPEED || 1.15)
const CUES_FILE = required('CUES_FILE')
const LINES = required('LINES').split(',')
const OUT = required('OUT')
const CHROMIUM = required('CHROMIUM')
const SCHEME = process.env.COLOR_SCHEME === 'dark' ? 'dark' : 'light'
/** When the guest cuts in: "I'll take it!" starts this long after she has said the suite's price. */
const CUT_IN_AFTER_PRICE_MS = Number(process.env.CUT_IN_AFTER_PRICE_MS || 300)
/** From a tap to the guest's line starting: the app starts listening, then the line is played 250 ms on. */
const LINE_LEAD_MS = 280
/** The model that times her words, to find when she says the price. */
const LISTEN_MODEL = process.env.LISTEN_MODEL ?? 'whisper-large-v3-turbo'
const WORK = join(dirname(OUT), 'harbour-light-dry-run')

function required(name: string): string {
    const value = process.env[name]
    if (!value) throw new Error(`${name} is not set: see the top of scripts/dry-run.ts`)
    return value
}

if (LINES.length !== 5) throw new Error('LINES needs the five lines, in order')
mkdirSync(WORK, { recursive: true })
writeFileSync(CUES_FILE, '')

function cues(): Cue[] {
    return readFileSync(CUES_FILE, 'utf8')
        .split('\n')
        .filter(Boolean)
        .map((line) => JSON.parse(line))
}

async function cue(name: string, after: number, timeoutMs = 60000): Promise<Cue> {
    const until = Date.now() + timeoutMs
    for (;;) {
        const found = cues().find((c) => c.cue === name && c.t > after)
        if (found) return found
        if (Date.now() > until) throw new Error(`no ${name} cue within ${timeoutMs} ms`)
        await new Promise((resolve) => setTimeout(resolve, 20))
    }
}

/**
 * When, in ms from the start of the piece's audio, she finishes saying the suite's price. Mauna's speak gives no word
 * timings, so the piece is spoken again by Mauna's speak (the same voice says it the same way) and its words timed by
 * Mauna's listen. If the price isn't among the words heard, it is estimated from where the price ends in the text
 * (`share`, from the cue), scaled by the audio's length.
 */
async function priceEnds(piece: string, share: number): Promise<{ ms: number; by: 'words' | 'estimate' }> {
    const speech = await fetch(`${MAUNA}/v1/speak?model=${encodeURIComponent(VOICE)}&encoding=linear16&container=wav&sample_rate=24000&speed=${SPEED}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: 'Token local' },
        body: JSON.stringify({ text: piece }),
    })
    if (!speech.ok) throw new Error(`speak: ${speech.status}`)
    const wav = await speech.arrayBuffer()
    const length = ((wav.byteLength - 44) / 2 / 24000) * 1000
    const heard = await fetch(`${MAUNA}/v1/listen?model=${encodeURIComponent(LISTEN_MODEL)}&language=en`, {
        method: 'POST',
        headers: { 'Content-Type': 'audio/wav', Authorization: 'Token local' },
        body: wav,
    })
    if (heard.ok) {
        const answer = (await heard.json()) as { results?: { channels?: { alternatives?: { words?: { word: string; punctuated_word?: string; end: number }[] }[] }[] } }
        const words = answer.results?.channels?.[0]?.alternatives?.[0]?.words ?? []
        const price = words.find((w) => /4,?800/.test(w.punctuated_word ?? w.word))
        if (price) return { ms: price.end * 1000, by: 'words' }
    }
    return { ms: share * length, by: 'estimate' }
}

/**
 * Runs in the page before the app. The microphone is a stream the runner plays the guest's lines into; every sound
 * the page plays, and the guest's lines, are also recorded, mixed, for the clip.
 */
function stage() {
    const w = window as unknown as Record<string, unknown>
    const mix = new AudioContext({ sampleRate: 48000 })
    const recorded = mix.createMediaStreamDestination()
    const taps = new WeakMap<BaseAudioContext, MediaStreamAudioDestinationNode>()
    const tap = (context: BaseAudioContext) => {
        let node = taps.get(context)
        if (!node && context instanceof AudioContext && context !== mix) {
            node = context.createMediaStreamDestination()
            taps.set(context, node)
            mix.createMediaStreamSource(node.stream).connect(recorded)
        }
        return node
    }
    const connect = AudioNode.prototype.connect as (...args: unknown[]) => unknown
    AudioNode.prototype.connect = function (this: AudioNode, ...args: unknown[]) {
        const result = connect.apply(this, args)
        if (args[0] instanceof AudioDestinationNode) {
            const node = tap(this.context)
            if (node) connect.call(this, node)
        }
        return result
    } as typeof AudioNode.prototype.connect

    const mic = new AudioContext({ sampleRate: 48000 })
    const micOut = mic.createMediaStreamDestination()
    navigator.mediaDevices.getUserMedia = async () => micOut.stream
    w.__say = async (base64: string) => {
        await mic.resume()
        const bytes = Uint8Array.from(atob(base64), (c) => c.charCodeAt(0))
        const buffer = await mic.decodeAudioData(bytes.buffer)
        const source = mic.createBufferSource()
        source.buffer = buffer
        source.connect(micOut)
        source.connect(tap(mic)!)
        const started = performance.timeOrigin + performance.now()
        source.start()
        await new Promise((resolve) => (source.onended = resolve))
        return { started, ended: started + buffer.duration * 1000 }
    }

    let recorder: MediaRecorder | null = null
    const chunks: Blob[] = []
    w.__record = async () => {
        await mix.resume()
        recorder = new MediaRecorder(recorded.stream, { mimeType: 'audio/webm;codecs=opus', audioBitsPerSecond: 128000 })
        recorder.ondataavailable = (e) => chunks.push(e.data)
        recorder.start(250)
        return performance.timeOrigin + performance.now()
    }
    w.__stopRecording = async () => {
        await new Promise((resolve) => {
            recorder!.onstop = resolve
            recorder!.stop()
        })
        const bytes = new Uint8Array(await new Blob(chunks).arrayBuffer())
        let binary = ''
        for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000))
        return btoa(binary)
    }
}

async function phase(page: Page): Promise<string> {
    return (await page.getAttribute('.hl-talk', 'data-phase')) ?? ''
}

async function waitForPhase(page: Page, want: string, timeoutMs = 60000): Promise<void> {
    await page.waitForSelector(`.hl-talk[data-phase="${want}"]`, { timeout: timeoutMs })
}

async function say(page: Page, file: string): Promise<{ started: number; ended: number }> {
    return page.evaluate((b64) => (window as unknown as { __say(b: string): Promise<{ started: number; ended: number }> }).__say(b64), readFileSync(file).toString('base64'))
}

const browser = await chromium.launch({
    executablePath: CHROMIUM,
    headless: true,
    args: [
        '--autoplay-policy=no-user-gesture-required',
        '--use-fake-ui-for-media-stream',
        '--mute-audio',
        // Headless Chromium hands the recorder frames at the page's CSS size unless the scale is forced: forced, they
        // are drawn at twice that, so the clip is a real 780 x 1688 and not one scaled up.
        '--force-device-scale-factor=2',
    ],
})
const context = await browser.newContext({
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 2,
    hasTouch: true,
    colorScheme: SCHEME,
    recordVideo: { dir: WORK, size: { width: 780, height: 1688 } },
})
await context.addInitScript(stage)
const videoStarted = Date.now()
const page = await context.newPage()
page.on('console', (m) => {
    if (m.type() === 'error' || m.type() === 'warning') console.log(`page ${m.type()}: ${m.text()}`)
})
await page.goto(APP)
await page.waitForSelector('.hl-talk')
const audioStarted: number = await page.evaluate(() => (window as unknown as { __record(): Promise<number> }).__record())
await page.waitForTimeout(1500)

const timings: { line: number; ended: number; firstAudio: number | null; appLatency: number | null }[] = []
const cutIn: { priceEnded?: number; by?: string; tapped?: number; lineStarted?: number } = {}
for (let i = 0; i < LINES.length; i++) {
    if (i > 0 && i !== 1) {
        await waitForPhase(page, 'idle', 90000)
        await page.waitForTimeout(900)
    }
    if (i === 1) {
        // Cut in as the suite's price lands: "I'll take it!" starts just after she says it.
        const price = await cue('price', 0, 90000)
        const ends = await priceEnds(String(price.piece), Number(price.endsAt))
        cutIn.priceEnded = price.t + ends.ms
        cutIn.by = ends.by
        const at = cutIn.priceEnded + CUT_IN_AFTER_PRICE_MS - LINE_LEAD_MS
        await page.waitForTimeout(Math.max(0, at - Date.now()))
        cutIn.tapped = Date.now()
    }
    await page.tap('.hl-talk')
    await waitForPhase(page, 'listening', 10000)
    await page.waitForTimeout(250)
    const spoken = await say(page, LINES[i])
    if (i === 1) {
        cutIn.lineStarted = spoken.started
        const after = (t?: number) => (t === undefined || cutIn.priceEnded === undefined ? '?' : `${Math.round(t - cutIn.priceEnded)} ms`)
        console.log(`cut in: price said (${cutIn.by}), tap ${after(cutIn.tapped)} after it, "I'll take it!" ${after(cutIn.lineStarted)} after it`)
    }
    const started = await cue('speech-started', spoken.ended, 60000).catch(() => null)
    timings.push({
        line: i + 1,
        ended: spoken.ended,
        firstAudio: started ? started.t - spoken.ended : null,
        appLatency: started ? Number(started.latency) : null,
    })
    console.log(`line ${i + 1}: first audio ${started ? Math.round(started.t - spoken.ended) : '?'} ms after the line ended (app: ${started ? Math.round(Number(started.latency)) : '?'} ms from the last word)`)
    if ((await phase(page)) === 'listening') await waitForPhase(page, 'thinking')
    if (i === 0) {
        await cue('piece-started', spoken.ended, 30000)
        await page.waitForTimeout(1500)
        await page.screenshot({ path: join(WORK, `${SCHEME}-speaking.png`) })
    }
}
await cue('confirmed', 0, 60000)
await waitForPhase(page, 'idle', 90000)
await page.waitForTimeout(2500)
await page.screenshot({ path: join(WORK, `${SCHEME}-confirmed.png`) })

const audio = Buffer.from(await page.evaluate(() => (window as unknown as { __stopRecording(): Promise<string> }).__stopRecording()), 'base64')
const video = page.video()
await page.close()
await context.close()
await browser.close()
const videoFile = await video!.path()
const audioFile = join(WORK, 'audio.webm')
writeFileSync(audioFile, audio)
writeFileSync(join(WORK, 'timings.json'), JSON.stringify({ videoStarted, audioStarted, timings, cutIn, cues: cues() }, null, 2))

// The audio began this long after the video: delay it by as much.
const offset = Math.max(0, (audioStarted - videoStarted) / 1000)
execFileSync('ffmpeg', [
    '-y', '-loglevel', 'error',
    '-i', videoFile,
    '-itsoffset', offset.toFixed(3), '-i', audioFile,
    '-map', '0:v', '-map', '1:a',
    '-c:v', 'libx264', '-pix_fmt', 'yuv420p', '-crf', '18', '-r', '30',
    '-c:a', 'aac', '-b:a', '160k',
    '-shortest', OUT,
])
console.log(existsSync(OUT) ? `wrote ${OUT}` : 'no clip written')
