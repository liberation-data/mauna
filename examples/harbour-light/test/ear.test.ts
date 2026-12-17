import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { EarHandlers } from '../src/session.ts'

/** A listen socket that opens (or fails) when the test says so, and records what is sent to it. */
class FakeSocket {
    readonly sent: number[] = []
    readonly calls: string[] = []
    /** Set to make sendMedia throw, as a socket closed under it does. */
    broken = false
    private readonly handlers: Record<string, ((value?: unknown) => void)[]> = {}
    private opened!: () => void
    private failed!: (error: Error) => void
    private readonly open = new Promise<void>((resolve, reject) => {
        this.opened = resolve
        this.failed = reject
    })
    on(event: string, handler: (value?: unknown) => void) {
        ;(this.handlers[event] ??= []).push(handler)
    }
    emit(event: string, value?: unknown) {
        for (const handler of this.handlers[event] ?? []) handler(value)
    }
    connect() {}
    waitForOpen() {
        return this.open
    }
    becomeOpen() {
        this.opened()
    }
    failToOpen(error: Error) {
        this.failed(error)
    }
    sendMedia(data: ArrayBuffer) {
        if (this.broken) throw new Error('socket is closed')
        this.sent.push(...new Int16Array(data))
    }
    sendCloseStream() {
        this.calls.push('CloseStream')
    }
    sendFinalize() {
        this.calls.push('Finalize')
    }
    close() {
        this.calls.push('close')
    }
}

let socket: FakeSocket
let connecting!: { resolve: () => void; reject: (error: Error) => void }
vi.mock('@deepgram/sdk', () => ({
    DeepgramClient: class {
        listen = {
            v1: {
                connect: async () => {
                    await new Promise<void>((resolve, reject) => (connecting = { resolve, reject }))
                    socket = new FakeSocket()
                    return socket
                },
            },
        }
    },
}))

/** The wall clock the ear reads, in ms: set by the test. */
let clock = 0
vi.mock('../src/cues.ts', () => ({ now: () => clock }))

/** The audio graph, as far as the ear uses it: the test posts the worklet's chunks and sees what is connected. */
let connected: Set<string>
let worklet: { port: { onmessage: ((event: { data: ArrayBuffer }) => void) | null } }
const node = (name: string) => ({
    connect(to: { name?: string }) {
        connected.add(`${name}->${to.name ?? '?'}`)
        return to
    },
    disconnect(to?: { name?: string }) {
        for (const edge of [...connected]) if (edge.startsWith(`${name}->`) && (!to || edge === `${name}->${to.name}`)) connected.delete(edge)
    },
    name,
})
class FakeContext {
    sampleRate = 1000 // 2 bytes a sample: 1 s is 2000 bytes, and the 3 s kept are 6000
    destination = { name: 'speakers' }
    audioWorklet = { addModule: async () => {} }
    resume = async () => {}
    createGain = () => ({ ...node('silence'), gain: { value: 1 } })
    createMediaStreamSource = () => node('mic')
}

const settle = () => new Promise((resolve) => setTimeout(resolve, 0))
/** The worklet posts `samples` as one chunk, its last sample heard at the clock's time. */
const post = (...samples: number[]) => worklet.port.onmessage?.({ data: new Int16Array(samples).buffer })

beforeEach(() => {
    clock = 0
    connected = new Set()
    worklet = undefined as never
    vi.stubGlobal('AudioContext', FakeContext)
    vi.stubGlobal(
        'AudioWorkletNode',
        class {
            port = { onmessage: null }
            constructor() {
                Object.assign(this, node('worklet'))
                worklet = this as never
            }
        },
    )
})
afterEach(() => vi.unstubAllGlobals())

async function makeEar() {
    const { MaunaEar } = await import('../src/ear.ts')
    return new MaunaEar({ url: 'http://mauna', apiKey: 'k', model: 'whisper', endpointing: 500, microphone: async () => ({}) as MediaStream })
}

function record() {
    const events: string[] = []
    const handlers: EarHandlers = {
        onPartial: (text) => events.push(`partial ${text}`),
        onHeard: (text, at) => events.push(`heard ${text} at ${at}`),
        onError: (error) => events.push(`error ${error.message}`),
    }
    return { events, handlers }
}

const final = (text: string, end: number) => ({ type: 'Results', is_final: true, speech_final: true, channel: { alternatives: [{ transcript: text, words: [{ end }] }] } })

describe('MaunaEar', () => {
    it('sends what the guest said while the socket opened, first and in order', async () => {
        const ear = await makeEar()
        const listening = ear.listen(record().handlers)
        await settle()
        post(1, 2) // before the socket is made
        connecting.resolve()
        await settle()
        post(3) // made, not yet open
        socket.becomeOpen()
        await listening
        post(4) // open
        expect(socket.sent).toEqual([1, 2, 3, 4])
    })

    it("places the speech's end from the start of the audio it kept", async () => {
        const ear = await makeEar()
        const { events, handlers } = record()
        const listening = ear.listen(handlers)
        await settle()
        clock = 10_000
        post(...new Array(500).fill(7)) // 0.5 s, from 9.5 s
        connecting.resolve()
        await settle()
        socket.becomeOpen()
        await listening
        socket.emit('message', final('Hi.', 1.25))
        expect(events).toEqual(['heard Hi. at 10750'])
    })

    it('drops the oldest audio past 3 s, and times the speech from what it kept', async () => {
        const ear = await makeEar()
        const { events, handlers } = record()
        const listening = ear.listen(handlers)
        await settle()
        for (let s = 1; s <= 4; s++) {
            clock = s * 1000
            post(...new Array(1000).fill(s)) // 1 s each, the first from 0 s
        }
        connecting.resolve()
        await settle()
        socket.becomeOpen()
        await listening
        expect(socket.sent.length).toBe(3000)
        expect(socket.sent[0]).toBe(2)
        socket.emit('message', final('Hi.', 0.5))
        expect(events.at(-1)).toBe('heard Hi. at 1500')
    })

    it('times the speech from the first chunk sent when nothing was kept', async () => {
        const ear = await makeEar()
        const { events, handlers } = record()
        const listening = ear.listen(handlers)
        await settle()
        connecting.resolve()
        await settle()
        socket.becomeOpen()
        await listening
        clock = 5000
        post(...new Array(100).fill(1)) // 0.1 s, from 4.9 s
        socket.emit('message', final('Hi.', 1))
        expect(events.at(-1)).toBe('heard Hi. at 5900')
    })

    it('stops hearing when the socket cannot be made', async () => {
        const ear = await makeEar()
        const listening = ear.listen(record().handlers)
        await settle()
        expect(connected.has('mic->worklet')).toBe(true)
        connecting.reject(new Error('refused'))
        await expect(listening).rejects.toThrow('refused')
        expect([...connected]).toEqual([])
    })

    it('stops hearing, sends nothing, and closes when the socket fails to open', async () => {
        const ear = await makeEar()
        const listening = ear.listen(record().handlers)
        await settle()
        post(1)
        connecting.resolve()
        await settle()
        socket.failToOpen(new Error('no answer'))
        await expect(listening).rejects.toThrow('no answer')
        expect([...connected]).toEqual([])
        expect(socket.sent).toEqual([])
        expect(socket.calls).toContain('close')
    })

    it('reports a socket closed before it opened once, and stops hearing', async () => {
        const ear = await makeEar()
        const { events, handlers } = record()
        const listening = ear.listen(handlers)
        await settle()
        post(1)
        connecting.resolve()
        await settle()
        socket.emit('close')
        socket.failToOpen(new Error('closed'))
        await expect(listening).rejects.toThrow('closed')
        expect(events).toEqual(['error the listen socket closed'])
        expect([...connected]).toEqual([])
        expect(socket.sent).toEqual([])
    })

    it('sends nothing after a cancel, and a cancel after the turn ended is harmless', async () => {
        const ear = await makeEar()
        const { handlers } = record()
        const listening = ear.listen(handlers)
        await settle()
        connecting.resolve()
        await settle()
        socket.becomeOpen()
        const turn = await listening
        post(1)
        turn.cancel()
        post(2)
        expect(socket.sent).toEqual([1])
        expect([...connected]).toEqual([])
        expect(() => turn.cancel()).not.toThrow()
    })

    it('sends Finalize on finish once something was heard', async () => {
        const ear = await makeEar()
        const listening = ear.listen(record().handlers)
        await settle()
        connecting.resolve()
        await settle()
        socket.becomeOpen()
        const turn = await listening
        socket.emit('message', { type: 'Results', is_final: false, channel: { alternatives: [{ transcript: 'Hi' }] } })
        turn.finish()
        expect(socket.calls).toEqual(['Finalize'])
    })
    it('stops hearing and closes the stream when the turn ends', async () => {
        vi.useFakeTimers({ toFake: ['setTimeout'] })
        try {
            const ear = await makeEar()
            const { events, handlers } = record()
            const listening = ear.listen(handlers)
            await vi.advanceTimersByTimeAsync(0)
            connecting.resolve()
            await vi.advanceTimersByTimeAsync(0)
            socket.becomeOpen()
            await listening
            post(1)
            socket.emit('message', final('Hi.', 0.1))
            expect(events.at(-1)).toMatch(/^heard Hi\./)
            expect([...connected]).toEqual([])
            expect(socket.calls).toEqual(['CloseStream'])
            await vi.advanceTimersByTimeAsync(2000)
            expect(socket.calls).toEqual(['CloseStream', 'close'])
        } finally {
            vi.useRealTimers()
        }
    })

    it('hears the turn out after a finish', async () => {
        const ear = await makeEar()
        const { events, handlers } = record()
        const listening = ear.listen(handlers)
        await settle()
        connecting.resolve()
        await settle()
        socket.becomeOpen()
        const turn = await listening
        socket.emit('message', { type: 'Results', is_final: false, channel: { alternatives: [{ transcript: 'Hi' }] } })
        turn.finish()
        socket.emit('message', { type: 'Results', is_final: true, from_finalize: true, channel: { alternatives: [{ transcript: 'Hi.', words: [{ end: 0.4 }] }] } })
        expect(events.at(-1)).toMatch(/^heard Hi\. at /)
        expect([...connected]).toEqual([])
    })

    it('reports a socket error before it opened once, and stops hearing', async () => {
        const ear = await makeEar()
        const { events, handlers } = record()
        const listening = ear.listen(handlers)
        await settle()
        connecting.resolve()
        await settle()
        socket.emit('error', new Error('refused'))
        socket.failToOpen(new Error('refused'))
        await expect(listening).rejects.toThrow('refused')
        expect(events).toEqual(['error refused'])
        expect([...connected]).toEqual([])
    })

    it('stops hearing and closes when the kept audio cannot be sent', async () => {
        const ear = await makeEar()
        const listening = ear.listen(record().handlers)
        await settle()
        post(1)
        connecting.resolve()
        await settle()
        socket.broken = true
        socket.becomeOpen()
        await expect(listening).rejects.toThrow('socket is closed')
        expect([...connected]).toEqual([])
        expect(socket.calls).toEqual(['close'])
        post(2)
        expect(socket.sent).toEqual([])
    })
})
