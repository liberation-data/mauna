import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { VoiceHandlers } from '../src/session.ts'
import { MaunaVoice } from '../src/voice.ts'
import type { Playback } from '../src/voice.ts'

/** A speak socket the test drives: it records what is sent, and the test sends audio and messages back. */
class FakeSocket {
    readonly sent: string[] = []
    private readonly handlers: Record<string, ((value?: unknown) => void)[]> = {}
    on(event: string, handler: (value?: unknown) => void) {
        ;(this.handlers[event] ??= []).push(handler)
    }
    connect() {}
    async waitForOpen() {}
    sendText(message: { text: string }) {
        this.sent.push(`Speak ${message.text}`)
    }
    sendFlush() {
        this.sent.push('Flush')
    }
    sendClear() {
        this.sent.push('Clear')
    }
    emit(event: string, value?: unknown) {
        for (const handler of this.handlers[event] ?? []) handler(value)
    }
    audio(...samples: number[]) {
        this.emit('message', new Blob([new Int16Array(samples)]))
    }
    bytes(bytes: number[]) {
        this.emit('message', new Blob([new Uint8Array(bytes)]))
    }
    flushed() {
        this.emit('message', { type: 'Flushed' })
    }
}

const sockets: FakeSocket[] = []
/** What each speak socket was opened with. */
const opened: Record<string, unknown>[] = []

vi.mock('@deepgram/sdk', () => ({
    DeepgramClient: class {
        speak = {
            v1: {
                connect: async (args: Record<string, unknown>) => {
                    opened.push(args)
                    const socket = new FakeSocket()
                    sockets.push(socket)
                    return socket
                },
            },
        }
    },
}))

/** Playback whose clock the test sets; it records the samples played. */
class FakePlayback implements Playback {
    currentTime = 100
    played: number[][] = []
    play(samples: Int16Array, at: number): number {
        this.played.push([...samples])
        return at + samples.length / 24000
    }
    stopAll() {}
}

const settle = () => new Promise((resolve) => setTimeout(resolve, 0))

function setup(speed?: number) {
    const playback = new FakePlayback()
    const voice = new MaunaVoice({ url: 'http://mauna', apiKey: 'k', model: 'kokoro-af_heart', speed, playback: () => playback })
    const events: string[] = []
    const handlers: VoiceHandlers = {
        onPieceStart: (piece, index) => events.push(`start ${index} ${piece}`),
        onFinished: () => events.push('finished'),
        onError: (error) => events.push(`error ${error.message}`),
    }
    return { voice, playback, events, handlers }
}

beforeEach(() => {
    sockets.length = 0
    opened.length = 0
})

describe('the voice', () => {
    it('asks Mauna for its pace when it is given one, and for the model\'s own when not', async () => {
        const fast = setup(1.15)
        fast.voice.begin(fast.handlers)
        fast.voice.say('Lovely.')
        const own = setup()
        own.voice.begin(own.handlers)
        own.voice.say('Lovely.')
        await settle()
        expect(opened[0]).toMatchObject({ model: 'kokoro-af_heart', speed: 1.15 })
        expect(opened[1]).not.toHaveProperty('speed')
    })

    it('speaks each piece with a Flush, knows which is playing, and finishes when all are played', async () => {
        const { voice, playback, events, handlers } = setup()
        voice.begin(handlers)
        voice.say('Lovely.')
        voice.say('We have rooms.')
        voice.end()
        await settle()
        const socket = sockets[0]
        expect(socket.sent).toEqual(['Speak Lovely.', 'Flush', 'Speak We have rooms.', 'Flush'])
        socket.audio(1, 2)
        socket.flushed()
        socket.audio(3)
        socket.flushed()
        await vi.waitFor(() => expect(events).toEqual(['start 0 Lovely.', 'start 1 We have rooms.', 'finished']))
        expect(playback.played).toEqual([[1, 2], [3]])
    })

    it('tells how much of a written reply is left to play, once all its audio is in', async () => {
        const { voice, playback, handlers } = setup()
        voice.begin(handlers)
        voice.say('Shall I put that on the card we have on file?')
        // Still being written.
        expect(voice.remainingMs()).toBeNull()
        voice.end()
        await settle()
        // Written, but its audio isn't all in.
        expect(voice.remainingMs()).toBeNull()
        const socket = sockets[0]
        socket.audio(...new Array(2400).fill(1))
        await vi.waitFor(() => expect(playback.played).toHaveLength(1))
        expect(voice.remainingMs()).toBeNull()
        socket.flushed()
        // 0.1 s of audio, from 50 ms ahead: it ends at 100.15 s.
        await vi.waitFor(() => expect(voice.remainingMs()).toBeCloseTo(150))
        playback.currentTime = 100.1
        expect(voice.remainingMs()).toBeCloseTo(50)
        playback.currentTime = 100.3
        expect(voice.remainingMs()).toBe(0)
    })

    it('stops at once, giving what had started, and drops what comes until Mauna says Cleared', async () => {
        const { voice, playback, events, handlers } = setup()
        voice.begin(handlers)
        voice.say('One.')
        voice.say('Two.')
        await settle()
        const socket = sockets[0]
        socket.audio(1)
        await settle()
        playback.currentTime = 101
        expect(voice.stop()).toEqual(['One.'])
        await settle()
        expect(socket.sent.at(-1)).toBe('Clear')

        voice.begin(handlers)
        voice.say('Three.')
        socket.audio(2)
        socket.flushed()
        socket.emit('message', { type: 'Cleared' })
        socket.audio(3)
        socket.flushed()
        voice.end()
        await vi.waitFor(() => expect(events).toContain('finished'))
        expect(playback.played).toEqual([[1], [3]])
        expect(events).toEqual(['start 0 Three.', 'finished'])
    })

    it('speaks again after the socket closed in the middle of a reply', async () => {
        const { voice, playback, events, handlers } = setup()
        voice.begin(handlers)
        voice.say('One.')
        await settle()
        sockets[0].emit('close')
        expect(events).toEqual(['error the speak socket closed'])
        voice.stop()

        voice.begin(handlers)
        voice.say('Two.')
        voice.end()
        await settle()
        sockets[1].audio(5)
        sockets[1].flushed()
        await vi.waitFor(() => expect(events.at(-1)).toBe('finished'))
        expect(playback.played).toEqual([[5]])
    })

    it('speaks again after the socket closed before Mauna said Cleared', async () => {
        const { voice, playback, events, handlers } = setup()
        voice.begin(handlers)
        voice.say('One.')
        await settle()
        voice.stop()
        await settle()
        sockets[0].emit('close')

        voice.begin(handlers)
        voice.say('Two.')
        voice.end()
        await settle()
        sockets[1].audio(5)
        sockets[1].flushed()
        await vi.waitFor(() => expect(events.at(-1)).toBe('finished'))
        expect(playback.played).toEqual([[5]])
    })

    it('stops dropping audio when the Clear could not be sent', async () => {
        const { voice, playback, handlers } = setup()
        voice.begin(handlers)
        voice.say('One.')
        await settle()
        const socket = sockets[0]
        socket.sendClear = () => {
            throw new Error('the socket is closing')
        }
        voice.stop()
        await settle()

        voice.begin(handlers)
        voice.say('Two.')
        socket.audio(4)
        await vi.waitFor(() => expect(playback.played).toEqual([[4]]))
    })

    it('keeps an odd byte for the next chunk, but not from audio that was dropped', async () => {
        const { voice, playback, handlers } = setup()
        voice.begin(handlers)
        voice.say('One.')
        await settle()
        const socket = sockets[0]
        // 0x0201 split across two chunks.
        socket.bytes([1])
        socket.bytes([2])
        await vi.waitFor(() => expect(playback.played).toEqual([[0x0201]]))
        voice.stop()
        await settle()

        voice.begin(handlers)
        voice.say('Two.')
        // The cut-off reply's last chunk, odd, before Cleared.
        socket.bytes([9, 9, 9])
        socket.emit('message', { type: 'Cleared' })
        socket.audio(7)
        await vi.waitFor(() => expect(playback.played).toHaveLength(2))
        expect(playback.played[1]).toEqual([7])
    })
})
