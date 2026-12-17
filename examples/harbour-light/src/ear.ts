// The guest's side: the microphone, streamed to Mauna's listen socket through Deepgram's SDK, as linear16 at the
// audio context's own rate (Mauna resamples it for the model). A turn ends at Mauna's endpointing (a final with
// speech_final), at an UtteranceEnd after a final, or at a tap, which sends Finalize.

import { DeepgramClient } from '@deepgram/sdk'
import { now } from './cues.ts'
import { PendingAudio } from './pending-audio.ts'
import type { Ear, EarHandlers, Listening } from './session.ts'
import { TurnText } from './turn-text.ts'

/** Posts the microphone's samples as linear16, about every 100 ms. */
const WORKLET = `
class Linear16 extends AudioWorkletProcessor {
    constructor() {
        super()
        // The size is kept apart: a buffer, once posted, is transferred and reads as empty.
        this.size = Math.round(sampleRate / 10)
        this.buffer = new Int16Array(this.size)
        this.filled = 0
    }
    process(inputs) {
        const channel = inputs[0] && inputs[0][0]
        if (channel) {
            for (let i = 0; i < channel.length; i++) {
                const s = Math.max(-1, Math.min(1, channel[i]))
                this.buffer[this.filled++] = s < 0 ? s * 32768 : s * 32767
                if (this.filled === this.size) {
                    this.port.postMessage(this.buffer.buffer, [this.buffer.buffer])
                    this.buffer = new Int16Array(this.size)
                    this.filled = 0
                }
            }
        }
        return true
    }
}
registerProcessor('linear16', Linear16)
`

/** The most of the guest's audio kept while the listen socket opens; past it, the oldest is dropped. */
const MAX_PENDING_SECONDS = 3

type ListenSocket = Awaited<ReturnType<DeepgramClient['listen']['v1']['connect']>>

export interface EarOptions {
    readonly url: string
    readonly apiKey: string
    readonly model: string
    readonly endpointing: number
    /** The microphone; a dry run passes its own. */
    readonly microphone?: () => Promise<MediaStream>
}

export class MaunaEar implements Ear {
    private readonly client: DeepgramClient
    private readonly options: EarOptions
    private context: AudioContext | null = null
    private source: MediaStreamAudioSourceNode | null = null

    constructor(options: EarOptions) {
        this.options = options
        this.client = new DeepgramClient({ apiKey: options.apiKey, baseUrl: options.url })
    }

    async listen(handlers: EarHandlers): Promise<Listening> {
        const { context, source } = await this.microphone()
        await context.resume()
        // The microphone is heard from now, while the socket opens: what's said meanwhile is kept, and sent once it's
        // open, so the guest's first words aren't lost.
        const worklet = new AudioWorkletNode(context, 'linear16')
        // A node is only run while something pulls on it: a silent path to the speakers does.
        const silence = context.createGain()
        silence.gain.value = 0
        worklet.connect(silence).connect(context.destination)
        const pending = new PendingAudio(MAX_PENDING_SECONDS * context.sampleRate * 2)
        /** Wall-clock time of the audio's start, from the first chunk sent: audio time t is at zero + t s. */
        let zero: number | null = null
        let socket: ListenSocket | null = null
        let done = false
        let hearing = true
        /** Disconnects the turn's nodes, once. */
        const stopHearing = () => {
            if (!hearing) return
            hearing = false
            worklet.port.onmessage = null
            source.disconnect(worklet)
            worklet.disconnect()
            silence.disconnect()
        }
        worklet.port.onmessage = (event: MessageEvent<ArrayBuffer>) => {
            if (done) return
            const heardAt = now() - (event.data.byteLength / 2 / context.sampleRate) * 1000
            if (!socket) {
                zero = pending.push(event.data, heardAt)
                return
            }
            zero ??= heardAt
            socket.sendMedia(event.data)
        }
        source.connect(worklet)
        let open: ListenSocket
        try {
            open = await this.client.listen.v1.connect({
                model: this.options.model,
                language: 'en',
                encoding: 'linear16',
                sample_rate: context.sampleRate,
                channels: 1,
                punctuate: 'true',
                smart_format: 'true',
                interim_results: 'true',
                endpointing: this.options.endpointing,
                utterance_end_ms: 1000,
                vad_events: 'true',
                reconnectAttempts: 0,
            } as never)
        } catch (error) {
            stopHearing()
            throw error
        }
        const text = new TurnText()
        const end = (error?: Error) => {
            if (done) return
            done = true
            stopHearing()
            try {
                if (!error) open.sendCloseStream({ type: 'CloseStream' })
            } catch {
                // Already closed.
            }
            setTimeout(() => open.close(), 2000)
            if (error) handlers.onError(error)
            else handlers.onHeard(text.final(), (zero ?? now()) + text.endsAt() * 1000)
        }
        open.on('message', (message: unknown) => {
            if (done) return
            const verdict = text.add(message)
            if (verdict === 'partial') handlers.onPartial(text.sofar())
            if (verdict === 'ended') end()
        })
        open.on('close', () => end(done ? undefined : new Error('the listen socket closed')))
        open.on('error', (error: Error) => end(error))
        open.connect()
        /** Stops the turn on a failure while opening, before it was handed back. */
        const abort = (error: unknown): never => {
            if (!done) {
                done = true
                stopHearing()
                try {
                    open.close()
                } catch {
                    // Never opened, or closed already.
                }
            }
            throw error
        }
        try {
            await open.waitForOpen()
        } catch (error) {
            abort(error)
        }
        if (!done) {
            // What was heard while it opened goes first, in order; then the microphone goes straight to it.
            try {
                for (const chunk of pending.drain()) open.sendMedia(chunk)
            } catch (error) {
                abort(error)
            }
            socket = open
        }
        return {
            finish: () => {
                if (done) return
                if (text.final() || text.sofar()) {
                    text.finishing()
                    open.sendFinalize({ type: 'Finalize' })
                } else end()
            },
            cancel: () => {
                done = true
                stopHearing()
                open.close()
            },
        }
    }

    /** The microphone, asked for once and kept, so each turn starts at once. */
    private async microphone(): Promise<{ context: AudioContext; source: MediaStreamAudioSourceNode }> {
        if (this.context && this.source) return { context: this.context, source: this.source }
        const stream = await (this.options.microphone?.() ??
            navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true } }))
        const context = new AudioContext()
        await context.audioWorklet.addModule(URL.createObjectURL(new Blob([WORKLET], { type: 'text/javascript' })))
        this.context = context
        this.source = context.createMediaStreamSource(stream)
        return { context, source: this.source }
    }
}
