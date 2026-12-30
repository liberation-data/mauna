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
    sendText(message: { type: string; text?: string; sound?: string }) {
        this.sent.push(message.type === 'Speak' ? `Speak ${message.text}` : [message.type, message.sound].filter(Boolean).join(' '))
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
    workingStarted(sound = 'typing') {
        this.emit('message', { type: 'WorkingStarted', sound })
    }
    workingStopped() {
        this.emit('message', { type: 'WorkingStopped' })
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
    /** The working sound's samples, of those played. */
    filler: number[][] = []
    play(samples: Int16Array, at: number, filler = false): number {
        this.played.push([...samples])
        if (filler) this.filler.push([...samples])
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

    it('never says a reply finished before its last piece started, however short the piece', async () => {
        const { voice, playback, events, handlers } = setup()
        voice.begin(handlers)
        voice.say('Yes.')
        voice.end()
        await settle()
        sockets[0].audio(2)
        await settle()
        // The audio clock moves on before Flushed comes: the piece's 2 samples now end sooner, counted from the clock,
        // than they start counted from when they came.
        playback.currentTime += 0.1
        sockets[0].flushed()
        await vi.waitFor(() => expect(events).toContain('finished'))
        expect(events).toEqual(['start 0 Yes.', 'finished'])
    })

    it('holds the finish until every piece\'s start has been told, not just the first', async () => {
        const { voice, playback, events, handlers } = setup()
        voice.begin(handlers)
        voice.say('Yes.')
        voice.say('Do.')
        voice.end()
        await settle()
        sockets[0].audio(2)
        sockets[0].flushed()
        sockets[0].audio(2)
        await settle()
        // Past where both pieces end: the finish is due at once, ahead of both starts.
        playback.currentTime += 0.1
        sockets[0].flushed()
        await vi.waitFor(() => expect(events).toContain('finished'))
        expect(events).toEqual(['start 0 Yes.', 'start 1 Do.', 'finished'])
    })

    it('finishes a reply after one stopped while its piece was yet to start', async () => {
        const { voice, playback, events, handlers } = setup()
        voice.begin(handlers)
        voice.say('One moment.')
        await settle()
        sockets[0].audio(1)
        await settle()
        voice.stop()

        voice.begin(handlers)
        voice.say('Yes.')
        voice.end()
        await settle()
        sockets[0].emit('message', { type: 'Cleared' })
        sockets[0].audio(2)
        await settle()
        playback.currentTime += 0.1
        sockets[0].flushed()
        await vi.waitFor(() => expect(events).toContain('finished'))
        expect(events).toEqual(['start 0 Yes.', 'finished'])
    })

    it('finishes a reply begun, without a stop, while the last one\'s piece was yet to start', async () => {
        const { voice, playback, events, handlers } = setup()
        voice.begin(handlers)
        voice.say('One moment.')
        await settle()
        sockets[0].audio(1)
        await settle()

        voice.begin(handlers)
        voice.say('Yes.')
        voice.end()
        await settle()
        sockets[0].audio(2)
        await settle()
        playback.currentTime += 0.1
        sockets[0].flushed()
        await vi.waitFor(() => expect(events).toContain('finished'))
        expect(events).toEqual(['start 0 Yes.', 'finished'])
    })

    it('drops a held finish when the next reply begins, without a stop', async () => {
        const { voice, playback, events, handlers } = setup()
        voice.begin(handlers)
        voice.say('One moment.')
        voice.say('Still looking.')
        voice.end()
        await settle()
        // A second of audio, so the next piece's start stays due long after the finish is.
        sockets[0].audio(...new Array(24000).fill(1))
        sockets[0].flushed()
        sockets[0].audio(2)
        await settle()
        playback.currentTime += 2
        sockets[0].flushed()
        // The finish's timer runs, and finds a start still due: it is held.
        await settle()
        await settle()
        expect(events).not.toContain('finished')

        voice.begin(handlers)
        events.length = 0
        voice.say('Yes.')
        voice.end()
        await settle()
        sockets[0].audio(2)
        // This reply's Flushed hasn't come: the last one's finish mustn't follow its start.
        await vi.waitFor(() => expect(events).toContain('start 0 Yes.'))
        expect(events).toEqual(['start 0 Yes.'])
        sockets[0].flushed()
        await vi.waitFor(() => expect(events).toEqual(['start 0 Yes.', 'finished']))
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

    describe("with Mauna's working sound", () => {
        it('asks for it after what was said, plays its frames as no piece, and starts the piece after WorkingStopped', async () => {
            const { voice, playback, events, handlers } = setup()
            voice.begin(handlers)
            voice.say('One moment.')
            voice.startWorking('typing')
            voice.say('It has been declined.')
            voice.end()
            await settle()
            const socket = sockets[0]
            // A piece followed it, which ends it: no StopWorking.
            expect(socket.sent).toEqual(['Speak One moment.', 'Flush', 'StartWorking typing', 'Speak It has been declined.', 'Flush'])
            socket.audio(1)
            socket.flushed()
            socket.workingStarted()
            socket.audio(9, 9)
            socket.audio(9)
            await vi.waitFor(() => expect(playback.played).toHaveLength(3))
            // The sound isn't the next piece starting, nor what is left of the reply. The first piece's start is told
            // when its audio plays, LEAD_SECONDS after it came: waited for, not assumed.
            await vi.waitFor(() => expect(events).toEqual(['start 0 One moment.']))
            expect(voice.remainingMs()).toBeNull()
            socket.workingStopped()
            socket.audio(2)
            socket.flushed()
            await vi.waitFor(() => expect(events).toEqual(['start 0 One moment.', 'start 1 It has been declined.', 'finished']))
            expect(playback.played).toEqual([[1], [9, 9], [9], [2]])
            expect(playback.filler).toEqual([[9, 9], [9]])
        })

        it('plays its frames with no piece waiting, and stops it if nothing is said after it', async () => {
            const { voice, playback, events, handlers } = setup()
            voice.begin(handlers)
            voice.say('One moment.')
            voice.startWorking('typing')
            await settle()
            const socket = sockets[0]
            socket.audio(1)
            socket.flushed()
            socket.workingStarted()
            socket.audio(9)
            await vi.waitFor(() => expect(playback.filler).toEqual([[9]]))
            // The piece's start is told LEAD_SECONDS after its audio came: waited for, not assumed.
            await vi.waitFor(() => expect(events).toEqual(['start 0 One moment.']))
            voice.end()
            await settle()
            expect(socket.sent.at(-1)).toBe('StopWorking')
            // The fade, then WorkingStopped with nothing after it: the reply was over at its last piece.
            socket.audio(8)
            socket.workingStopped()
            await vi.waitFor(() => expect(events).toEqual(['start 0 One moment.', 'finished']))
            expect(playback.filler).toEqual([[9], [8]])

            // The next reply's audio is its own, not the sound's.
            voice.begin(handlers)
            voice.say('Lovely.')
            voice.end()
            await settle()
            socket.audio(3)
            socket.flushed()
            await vi.waitFor(() => expect(events).toEqual(['start 0 One moment.', 'finished', 'start 0 Lovely.', 'finished']))
            expect(playback.filler).toEqual([[9], [8]])
        })

        it('clears it when cut off while it plays, with WorkingStopped before Cleared', async () => {
            const { voice, playback, events, handlers } = setup()
            voice.begin(handlers)
            voice.say('One moment.')
            voice.startWorking('typing')
            await settle()
            const socket = sockets[0]
            socket.audio(1)
            socket.flushed()
            socket.workingStarted()
            socket.audio(9)
            await vi.waitFor(() => expect(playback.filler).toHaveLength(1))
            // Its start is told as its audio plays: cut off before that, it would be heard but never told.
            await vi.waitFor(() => expect(events).toEqual(['start 0 One moment.']))
            playback.currentTime = 101
            // Every piece is spoken, but the sound plays on: Mauna is asked to drop it.
            expect(voice.stop()).toEqual(['One moment.'])
            await settle()
            expect(socket.sent.at(-1)).toBe('Clear')

            voice.begin(handlers)
            voice.say('Two.')
            voice.end()
            socket.audio(9)
            socket.workingStopped()
            socket.emit('message', { type: 'Cleared' })
            socket.audio(2)
            socket.flushed()
            await vi.waitFor(() => expect(events).toContain('finished'))
            expect(events).toEqual(['start 0 One moment.', 'start 0 Two.', 'finished'])
            expect(playback.played).toEqual([[1], [9], [2]])
        })

        it('opens no socket just to stop it once the socket it played on has closed', async () => {
            const { voice, events, handlers } = setup()
            voice.begin(handlers)
            voice.startWorking('typing')
            await settle()
            sockets[0].workingStarted()
            sockets[0].emit('close')
            voice.end()
            await settle()
            // The sound went with the socket: nothing to stop, and no new socket that could fail a finished reply.
            expect(sockets).toHaveLength(1)
            expect(sockets[0].sent).toEqual(['StartWorking typing'])
            await vi.waitFor(() => expect(events).toEqual(['finished']))
        })

        it("takes a new socket's audio as speech after one closed while the sound played", async () => {
            const { voice, playback, events, handlers } = setup()
            voice.begin(handlers)
            voice.startWorking('typing')
            await settle()
            sockets[0].workingStarted()
            sockets[0].emit('close')

            // No WorkingStopped followed on the closed socket.
            voice.say('Declined.')
            voice.end()
            await settle()
            sockets[1].audio(2)
            sockets[1].flushed()
            await vi.waitFor(() => expect(events).toEqual(['start 0 Declined.', 'finished']))
            expect(playback.filler).toEqual([])
        })

        it('sends no Clear when cut off once a piece after it has been spoken', async () => {
            const { voice, handlers } = setup()
            voice.begin(handlers)
            voice.startWorking('typing')
            voice.say('Declined.')
            await settle()
            const socket = sockets[0]
            socket.workingStarted()
            socket.workingStopped()
            socket.audio(2)
            socket.flushed()
            await settle()
            voice.stop()
            await settle()
            expect(socket.sent).toEqual(['StartWorking typing', 'Speak Declined.', 'Flush'])
        })
    })
})
