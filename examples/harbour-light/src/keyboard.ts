// The sound of her typing while she prices the stay or charges the card on file: a sound effect, not a model. By default it is a recording
// (public/sounds/typing.ogg, or VITE_TYPING_SOUND), looped while she types and faded in and out. If the recording
// won't load, the clacks are made here with Web Audio, from short bursts of filtered noise at uneven intervals.

/** A sound that plays until it is stopped. */
export interface Sound {
    start(): void
    stop(): void
}

const FADE_IN = 0.08
const FADE_OUT = 0.15

/** Key clacks, made here: a click every 60 to 190 ms, now and then a lower, longer one (the space bar). */
export class KeyboardSound implements Sound {
    private context: AudioContext | null = null
    private noise: AudioBuffer | null = null
    private timer: ReturnType<typeof setTimeout> | null = null
    private readonly volume: number
    private readonly recordingVolume: number
    private readonly recording: Promise<AudioBuffer | null> | null
    private playing: { source: AudioBufferSourceNode; gain: GainNode } | null = null
    private started = false

    /**
     * `url`: a recording to loop instead of the made clacks, at `recordingVolume`: 0.35 (about 9 dB down) by default,
     * which puts a recording levelled to about −30 LUFS, as the app's own is, under her voice, as typing in the room
     * would sound. If it won't load, the clacks play, at `volume`.
     */
    constructor(options: { volume?: number; url?: string | null; recordingVolume?: number } = {}) {
        this.volume = options.volume ?? 0.35
        this.recordingVolume = options.recordingVolume ?? 0.35
        this.recording = options.url ? this.load(options.url) : null
    }

    start(): void {
        if (this.started) return
        this.started = true
        const context = this.audio()
        void context.resume()
        if (!this.recording) return this.clacks()
        void this.recording.then((buffer) => {
            // Stopped since, or already playing (started, stopped and started again while it was decoding).
            if (!this.started || this.playing || this.timer !== null) return
            if (buffer) this.loop(buffer)
            else this.clacks()
        })
    }

    stop(): void {
        this.started = false
        if (this.timer !== null) clearTimeout(this.timer)
        this.timer = null
        const playing = this.playing
        this.playing = null
        if (playing) {
            const at = this.context!.currentTime
            playing.gain.gain.cancelScheduledValues(at)
            playing.gain.gain.setValueAtTime(playing.gain.gain.value, at)
            playing.gain.gain.linearRampToValueAtTime(0, at + FADE_OUT)
            playing.source.stop(at + FADE_OUT + 0.01)
        }
    }

    private audio(): AudioContext {
        return (this.context ??= new AudioContext())
    }

    private async load(url: string): Promise<AudioBuffer | null> {
        try {
            const response = await fetch(url)
            if (!response.ok) return null
            // Decoded without a live context: none is made until it first plays.
            return await new OfflineAudioContext(1, 1, 48000).decodeAudioData(await response.arrayBuffer())
        } catch {
            return null
        }
    }

    private loop(buffer: AudioBuffer): void {
        const context = this.audio()
        const at = context.currentTime
        const source = context.createBufferSource()
        source.buffer = buffer
        source.loop = true
        const gain = context.createGain()
        gain.gain.setValueAtTime(0, at)
        gain.gain.linearRampToValueAtTime(this.recordingVolume, at + FADE_IN)
        source.connect(gain).connect(context.destination)
        source.start(at)
        this.playing = { source, gain }
    }

    private clacks(): void {
        this.noise ??= whiteNoise(this.audio(), 0.08)
        const next = () => {
            this.clack(Math.random() < 0.12)
            this.timer = setTimeout(next, 60 + Math.random() * 130)
        }
        next()
    }

    private clack(spaceBar: boolean): void {
        const context = this.audio()
        const at = context.currentTime + 0.005
        const source = context.createBufferSource()
        source.buffer = this.noise
        source.playbackRate.value = 0.9 + Math.random() * 0.2
        const filter = context.createBiquadFilter()
        filter.type = 'bandpass'
        filter.frequency.value = spaceBar ? 900 + Math.random() * 300 : 2200 + Math.random() * 2200
        filter.Q.value = spaceBar ? 2.5 : 4 + Math.random() * 3
        const gain = context.createGain()
        const peak = this.volume * (spaceBar ? 1.1 : 0.6 + Math.random() * 0.5)
        const length = spaceBar ? 0.06 : 0.025 + Math.random() * 0.015
        gain.gain.setValueAtTime(0, at)
        gain.gain.linearRampToValueAtTime(peak, at + 0.002)
        gain.gain.exponentialRampToValueAtTime(0.0001, at + length)
        source.connect(filter).connect(gain).connect(context.destination)
        source.start(at, Math.random() * 0.04, length + 0.01)
    }
}

function whiteNoise(context: AudioContext, seconds: number): AudioBuffer {
    const buffer = context.createBuffer(1, Math.round(context.sampleRate * seconds), context.sampleRate)
    const data = buffer.getChannelData(0)
    for (let i = 0; i < data.length; i++) data[i] = Math.random() * 2 - 1
    return buffer
}
