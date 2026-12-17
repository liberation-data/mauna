import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { KeyboardSound } from '../src/keyboard.ts'

/** Just enough Web Audio to count what plays: looped sources (the recording) and one-shot clacks. */
class FakeParam {
    value = 0
    setValueAtTime() {}
    linearRampToValueAtTime() {}
    exponentialRampToValueAtTime() {}
    cancelScheduledValues() {}
}
const node = () => ({ connect: (next: unknown) => next })
let contexts = 0
let loops: { stopped: boolean }[] = []
let clacks = 0
class FakeAudioContext {
    currentTime = 0
    sampleRate = 48000
    destination = {}
    constructor() {
        contexts++
    }
    resume() {
        return Promise.resolve()
    }
    createBuffer(_: number, length: number) {
        return { getChannelData: () => new Float32Array(length) }
    }
    createBufferSource() {
        const source = {
            ...node(),
            buffer: null as unknown,
            loop: false,
            playbackRate: new FakeParam(),
            stopped: false,
            start() {
                if (source.loop) loops.push(source)
                else clacks++
            },
            stop() {
                source.stopped = true
            },
        }
        return source
    }
    createGain() {
        return { ...node(), gain: new FakeParam() }
    }
    createBiquadFilter() {
        return { ...node(), type: '', frequency: new FakeParam(), Q: new FakeParam() }
    }
}
let decode: () => Promise<unknown>
class FakeOfflineAudioContext {
    decodeAudioData() {
        return decode()
    }
}
const settle = () => new Promise((resolve) => setTimeout(resolve, 0))

beforeEach(() => {
    contexts = 0
    loops = []
    clacks = 0
    decode = () => Promise.resolve({ duration: 3 })
    vi.stubGlobal('AudioContext', FakeAudioContext)
    vi.stubGlobal('OfflineAudioContext', FakeOfflineAudioContext)
    vi.stubGlobal('fetch', () => Promise.resolve({ ok: true, arrayBuffer: () => Promise.resolve(new ArrayBuffer(8)) }))
})
afterEach(() => {
    vi.unstubAllGlobals()
    vi.useRealTimers()
})

describe('the typing sound', () => {
    it('loads the recording without a live audio context, and loops it while it plays', async () => {
        const sound = new KeyboardSound({ url: '/sounds/typing.ogg' })
        await settle()
        expect(contexts).toBe(0)
        sound.start()
        await settle()
        expect(loops).toHaveLength(1)
        expect(clacks).toBe(0)
        sound.stop()
        expect(loops[0].stopped).toBe(true)
    })

    it('plays nothing if stopped before the recording has decoded', async () => {
        let done = (_: unknown) => {}
        decode = () => new Promise((resolve) => (done = resolve))
        const sound = new KeyboardSound({ url: '/sounds/typing.ogg' })
        await settle()
        sound.start()
        sound.stop()
        done({ duration: 3 })
        await settle()
        expect(loops).toHaveLength(0)
        expect(clacks).toBe(0)
    })

    it('plays once if started, stopped and started again while it decodes', async () => {
        let done = (_: unknown) => {}
        decode = () => new Promise((resolve) => (done = resolve))
        const sound = new KeyboardSound({ url: '/sounds/typing.ogg' })
        await settle()
        sound.start()
        sound.stop()
        sound.start()
        done({ duration: 3 })
        await settle()
        expect(loops).toHaveLength(1)
    })

    it('makes its own clacks if the recording won’t load, once, and stops them', async () => {
        vi.useFakeTimers()
        decode = () => Promise.reject(new Error('cannot decode'))
        const sound = new KeyboardSound({ url: '/sounds/typing.ogg' })
        sound.start()
        sound.stop()
        sound.start()
        await vi.advanceTimersByTimeAsync(0)
        expect(loops).toHaveLength(0)
        // One chain of clacks, not two: two would each clack at once.
        const first = clacks
        expect(first).toBe(1)
        await vi.advanceTimersByTimeAsync(1000)
        expect(clacks - first).toBeGreaterThanOrEqual(5)
        sound.stop()
        const stopped = clacks
        await vi.advanceTimersByTimeAsync(1000)
        expect(clacks).toBe(stopped)
    })
})
