import { describe, expect, it } from 'vitest'
import type { ChatClient, ChatEvent, ChatRequest } from '../src/chat.ts'
import { EMPTY_BOOKING, total } from '../src/booking.ts'
import { DECLINE_LINE } from '../src/prompts.ts'
import { cueLine, cueSink } from '../src/cues.ts'
import type { CueName } from '../src/cues.ts'
import { runReply, updateBooking } from '../src/reply.ts'
import { anotherAt, onFileAt, Session, suitePriceAt } from '../src/session.ts'
import type { Ear, EarHandlers, Listening, Voice, VoiceHandlers } from '../src/session.ts'

const TODAY = new Date(2026, 11, 17)
const tick = () => new Promise((resolve) => setTimeout(resolve, 0))

/** A chat model whose replies the test writes: each `stream` waits for the test to send its events. */
class FakeChat implements ChatClient {
    readonly model = 'fake'
    readonly requests: ChatRequest[] = []
    readonly bookings: string[] = []
    private streams: { push(e: ChatEvent): void; close(): void }[] = []

    async *stream(request: ChatRequest, signal?: AbortSignal): AsyncIterable<ChatEvent> {
        this.requests.push(request)
        const queue: (ChatEvent | null)[] = []
        let wake: (() => void) | null = null
        this.streams.push({
            push: (e) => (queue.push(e), wake?.()),
            close: () => (queue.push(null), wake?.()),
        })
        for (;;) {
            if (signal?.aborted) throw new DOMException('aborted', 'AbortError')
            const next = queue.shift()
            if (next === null) return
            if (next) {
                yield next
                continue
            }
            await new Promise<void>((resolve) => {
                wake = resolve
                signal?.addEventListener('abort', () => resolve(), { once: true })
            })
        }
    }

    /** While set, the booking model's answers wait for it. */
    held: Promise<void> | null = null

    async complete(request: ChatRequest): Promise<string> {
        this.requests.push(request)
        const answer = this.bookings.shift() ?? '{}'
        await this.held
        return answer
    }

    /** The latest stream: send text, a tool call, or the end. */
    get open() {
        return this.streams.at(-1)!
    }

    text(t: string) {
        this.open.push({ kind: 'text', text: t })
    }
}

class FakeEar implements Ear {
    handlers: EarHandlers | null = null
    finished = 0
    cancelled = 0
    async listen(handlers: EarHandlers): Promise<Listening> {
        this.handlers = handlers
        return { finish: () => this.finished++, cancel: () => this.cancelled++ }
    }
    hear(text: string, at = 1000) {
        this.handlers!.onHeard(text, at)
    }
}

class FakeVoice implements Voice {
    handlers: VoiceHandlers | null = null
    said: string[] = []
    ended = false
    started = 0
    stops = 0
    begin(handlers: VoiceHandlers) {
        this.handlers = handlers
        this.said = []
        this.ended = false
        this.started = 0
    }
    say(piece: string) {
        this.said.push(piece)
    }
    end() {
        this.ended = true
    }
    stop() {
        this.stops++
        return this.said.slice(0, this.started)
    }
    /** What is left of a written reply to play, as a test sets it. */
    remaining: number | null = null
    remainingMs() {
        return this.remaining
    }
    /** The next piece starts playing, at `at`. */
    play(at: number) {
        const i = this.started++
        this.handlers!.onPieceStart(this.said[i], i, at)
    }
}

/** The keyboard: whether it is playing, and how often it started. */
class FakeKeyboard {
    playing = false
    starts = 0
    start() {
        this.playing = true
        this.starts++
    }
    stop() {
        this.playing = false
    }
}

function setup(processingMs = 0) {
    const ear = new FakeEar()
    const voice = new FakeVoice()
    const chat = new FakeChat()
    const keyboard = new FakeKeyboard()
    const cues: { cue: CueName; detail?: Record<string, unknown> }[] = []
    const session = new Session({ ear, voice, chat, keyboard, processingMs, today: () => TODAY, cue: (cue, detail) => cues.push({ cue, detail }) })
    return { ear, voice, chat, keyboard, cues, session }
}

describe('a turn', () => {
    it('listens on a tap, replies to what was heard, and speaks it piece by piece', async () => {
        const { ear, voice, chat, cues, session } = setup()
        session.tap()
        await tick()
        expect(session.current.phase).toBe('listening')
        ear.handlers!.onPartial('Hi')
        expect(session.current.partial).toBe('Hi')
        ear.hear('Hi! A nice room, please.', 1000)
        await tick()
        expect(session.current.phase).toBe('thinking')
        expect(session.current.turns).toEqual([{ who: 'guest', text: 'Hi! A nice room, please.' }])

        chat.text('Lovely. We have')
        await tick()
        expect(voice.said).toEqual(['Lovely.'])
        expect(session.current.writing).toBe('Lovely. We have')
        voice.play(3400)
        expect(session.current.phase).toBe('speaking')
        expect(session.current.latencies).toEqual([2400])

        chat.text(' rooms.')
        chat.open.close()
        await tick()
        expect(voice.said).toEqual(['Lovely.', 'We have rooms.'])
        expect(voice.ended).toBe(true)
        voice.play(4000)
        voice.handlers!.onFinished()
        expect(session.current.phase).toBe('idle')
        expect(session.current.turns.at(-1)).toEqual({ who: 'desk', text: 'Lovely. We have rooms.', cutOff: false })
        expect(cues.map((c) => c.cue)).toEqual([
            'listening-started',
            'listening-stopped',
            'speech-started',
            'piece-started',
            'booking',
            'piece-started',
            'speech-ended',
        ])
    })

    it('looks the catalogue up for her before her first reply, and only then', async () => {
        const { ear, voice, chat, session } = setup()
        session.tap()
        await tick()
        ear.hear('A room?')
        await tick()
        expect(chat.requests).toHaveLength(1)
        expect(chat.requests[0].tool_choice).toBe('auto')
        const lookedUp = chat.requests[0].messages.slice(-2)
        expect(lookedUp[0]).toMatchObject({ role: 'assistant', content: null, tool_calls: [{ id: 'catalogue', function: { name: 'look_up_catalogue' } }] })
        expect(lookedUp[1]).toMatchObject({ role: 'tool', tool_call_id: 'catalogue' })
        expect(JSON.parse((lookedUp[1] as { content: string }).content).rooms).toHaveLength(3)
        chat.text('Yes.')
        chat.open.close()
        await tick()
        voice.play(2000)
        voice.handlers!.onFinished()
        session.tap()
        await tick()
        ear.hear('And?')
        await tick()
        const later = chat.requests.at(-1)!.messages
        expect(later.filter((m) => m.role === 'tool')).toHaveLength(1)
        expect(later.at(-1)).toMatchObject({ role: 'user' })
    })

    it('ends listening early on a tap, and goes idle if nothing was said', async () => {
        const { ear, chat, session } = setup()
        session.tap()
        await tick()
        session.tap()
        expect(ear.finished).toBe(1)
        ear.hear('  ')
        await tick()
        expect(session.current.phase).toBe('idle')
        expect(chat.requests).toEqual([])
    })

    it('says what went wrong when the reply fails', async () => {
        const { ear, voice, chat, session } = setup()
        chat.stream = async function* () {
            throw new Error('chat: 503 busy')
        }
        session.tap()
        await tick()
        ear.hear('Hi')
        await tick()
        expect(voice.stops).toBe(1)
        expect(session.current).toMatchObject({
            phase: 'idle',
            error: "Couldn't reply: chat: 503 busy. Check that the Fornax4j server is running, then tap Talk to try again.",
        })
    })

    it('stops writing the reply when the voice fails, and says so', async () => {
        const { ear, voice, chat, session } = setup()
        session.tap()
        await tick()
        ear.hear('Hi')
        await tick()
        chat.text('Hello. ')
        await tick()
        voice.handlers!.onError(new Error('the speak socket closed'))
        expect(session.current).toMatchObject({
            phase: 'idle',
            error: "Couldn't speak: the speak socket closed. Check that Mauna is running, then tap Talk to try again.",
        })
        chat.text('Still talking. More')
        await tick()
        expect(voice.said).toEqual(['Hello.'])
    })

    it('says what went wrong when listening fails', async () => {
        const { ear, session } = setup()
        session.tap()
        await tick()
        ear.handlers!.onError(new Error('no microphone'))
        expect(session.current).toMatchObject({ phase: 'idle', error: "Couldn't listen: no microphone. Check that Mauna is running and the microphone is allowed, then tap Talk." })
    })
})

describe('cutting in', () => {
    async function offerTheSuite() {
        const s = setup()
        s.session.tap()
        await tick()
        s.ear.hear('A nice room, please.')
        await tick()
        s.chat.text('Lovely. The Harbour View Room is $280 a night. ')
        s.chat.text('Or, if you’re feeling fancy, the Presidential Suite at $4,800 a night. ')
        await tick()
        // Three pieces: "Lovely.", the Harbour View, and the suite.
        s.voice.play(2000)
        s.voice.play(3000)
        s.voice.play(4500)
        return s
    }

    it('cues the moment the suite’s price starts playing, with where in the piece the price ends', async () => {
        const { cues } = await offerTheSuite()
        const piece = 'Or, if you’re feeling fancy, the Presidential Suite at $4,800 a night.'
        expect(cues.filter((c) => c.cue === 'price')).toEqual([
            { cue: 'price', detail: { piece, endsAt: (piece.indexOf('4,800') + 5) / piece.length } },
        ])
    })

    it('finds the suite’s price however it is written, and only that price', () => {
        expect(suitePriceAt('At $4,800.')).toBeCloseTo(9 / 10)
        expect(suitePriceAt('At 4800 dollars.')).toBeCloseTo(7 / 16)
        expect(suitePriceAt('The Presidential Suite it is.')).toBeNull()
        expect(suitePriceAt('The Garden Room is $210 a night.')).toBeNull()
    })

    it('stops her at once, keeps what was heard, and listens', async () => {
        const { ear, voice, chat, cues, session } = await offerTheSuite()
        session.tap()
        expect(voice.stops).toBe(1)
        expect(session.current.phase).toBe('listening')
        expect(session.current.turns.at(-1)).toEqual({
            who: 'desk',
            text: 'Lovely. The Harbour View Room is $280 a night. Or, if you’re feeling fancy, the Presidential Suite at $4,800 a night.',
            cutOff: true,
        })
        expect(cues.filter((c) => c.cue === 'speech-ended')).toEqual([{ cue: 'speech-ended', detail: { interrupted: true } }])

        // Late text from the cut-off reply goes nowhere.
        await tick()
        ear.hear("I'll take it!")
        await tick()
        const asked = chat.requests.at(-1)!.messages
        expect(asked.at(-1)).toEqual({
            role: 'user',
            content: '(cutting in as you say "Or, if you’re feeling fancy, the Presidential Suite at $4,800 a night.") I\'ll take it!',
        })
    })

    it('ignores a piece that starts after she was cut off', async () => {
        const { voice, session } = await offerTheSuite()
        const stale = voice.handlers!
        session.tap()
        stale.onPieceStart('late', 2, 5000)
        stale.onFinished()
        expect(session.current.phase).toBe('listening')
        expect(session.current.latencies).toHaveLength(1)
    })

    it('cuts in while she is still thinking, before a word', async () => {
        const { ear, voice, chat, session } = setup()
        session.tap()
        await tick()
        ear.hear('Hello?')
        await tick()
        session.tap()
        await tick()
        expect(voice.stops).toBe(1)
        expect(session.current.phase).toBe('listening')
        expect(session.current.turns).toEqual([{ who: 'guest', text: 'Hello?' }])
        // The catalogue is looked up again: the cut-off reply's lookup was dropped.
        ear.hear('Hi')
        await tick()
        expect(chat.requests.at(-1)!.messages.filter((m) => m.role === 'tool')).toHaveLength(1)
    })
})

describe('answering as she finishes', () => {
    /** She asks to charge the card on file; the guest taps with `left` ms of her reply still to play. */
    async function askAndTap(left: number | null, ended = true) {
        const s = setup()
        s.session.tap()
        await tick()
        s.ear.hear('All the extras, please.')
        await tick()
        s.chat.text('Lovely, that’s $11,300. Shall I put that on the card we have on file?')
        if (ended) s.chat.open.close()
        await tick()
        await tick()
        s.voice.play(1000)
        // Still being written, the question isn't a whole piece yet.
        if (ended) s.voice.play(2000)
        s.voice.remaining = left
        s.session.tap()
        return s
    }

    it('cues the question as it starts playing, with where "file" ends', async () => {
        const piece = 'Shall I put that on the card we have on file?'
        expect(onFileAt(piece)).toBeCloseTo(44 / 45)
        expect(onFileAt('Lovely.')).toBeNull()
        const { cues } = await askAndTap(null)
        expect(cues.filter((c) => c.cue === 'on-file')).toEqual([{ cue: 'on-file', detail: { piece, endsAt: 44 / 45 } }])
    })

    it('answers her, and doesn’t cut her off, with no more than the end of her last word left to play', async () => {
        const { voice, cues, session } = await askAndTap(250)
        // She is left to finish; the reply was heard whole.
        expect(voice.stops).toBe(0)
        expect(session.current.phase).toBe('listening')
        expect(session.current.turns.at(-1)).toEqual({ who: 'desk', text: 'Lovely, that’s $11,300. Shall I put that on the card we have on file?', cutOff: false })
        expect(cues.filter((c) => c.cue === 'speech-ended')).toEqual([{ cue: 'speech-ended', detail: { interrupted: false } }])
        // Her last audio ending later changes nothing.
        voice.handlers!.onFinished()
        expect(session.current.phase).toBe('listening')
    })

    it('cuts in with more of her reply left to play', async () => {
        const { voice, session } = await askAndTap(400)
        expect(voice.stops).toBe(1)
        expect(session.current.turns.at(-1)).toMatchObject({ who: 'desk', cutOff: true })
    })

    it('cuts in while her reply is still being written, however little audio is left', async () => {
        const { voice, session } = await askAndTap(null, false)
        expect(voice.stops).toBe(1)
        expect(session.current.turns.at(-1)).toMatchObject({ who: 'desk', cutOff: true })
    })
})

describe('the card', () => {
    it('follows each turn of the guest’s, from the conversation up to their words', async () => {
        const { ear, voice, chat, cues, session } = setup()
        chat.bookings.push(JSON.stringify({ latest_line: 'asks for a room', check_in: 'friday', nights: 2, guests: null, room: null, add_ons: [] }))
        session.tap()
        await tick()
        ear.hear('A nice room for Friday. Two nights.')
        await tick()
        chat.text('Lovely.')
        chat.open.close()
        await tick()
        await tick()
        const asked = chat.requests.at(-1)!
        expect(asked.response_format).toMatchObject({ type: 'json_schema' })
        expect(asked.messages[1].content).toContain("The guest's latest line: A nice room for Friday. Two nights.")
        expect(asked.messages[1].content).not.toContain('Receptionist: Lovely.')
        expect(session.current.booking).toMatchObject({ checkIn: new Date(2026, 11, 18), nights: 2, roomId: null })
        voice.play(1)
        voice.handlers!.onFinished()
        expect(cues.map((c) => c.cue)).toContain('booking')
    })

    it('still follows a turn whose reply was cut off', async () => {
        const { ear, chat, session } = setup()
        chat.bookings.push(JSON.stringify({ latest_line: 'asks for a room', check_in: 'friday', nights: 2, guests: null, room: null, add_ons: [] }))
        session.tap()
        await tick()
        ear.hear('Friday, two nights.')
        await tick()
        session.tap()
        await tick()
        await tick()
        expect(session.current.booking.nights).toBe(2)
    })

    it('says when the card couldn’t be updated', async () => {
        const { ear, chat, session } = setup()
        chat.complete = async () => {
            throw new Error('chat: 500')
        }
        session.tap()
        await tick()
        ear.hear('Friday.')
        await tick()
        chat.text('Lovely.')
        chat.open.close()
        await tick()
        await tick()
        expect(session.current.error).toBe("Couldn't update the card: chat: 500. It catches up at your next turn.")
    })

    it('doesn’t fill a new card from the conversation it started over from', async () => {
        const { ear, chat, session } = setup()
        chat.bookings.push(JSON.stringify({ latest_line: 'asks for a room', check_in: 'friday', nights: 2, guests: null, room: null, add_ons: [] }))
        session.tap()
        await tick()
        ear.hear('Friday, two nights.')
        await tick()
        session.reset()
        await tick()
        await tick()
        expect(session.current.booking.nights).toBeNull()
        expect(chat.requests).toHaveLength(1)
    })

    it('starts over', async () => {
        const { ear, chat, session } = setup()
        session.tap()
        await tick()
        ear.hear('Hi')
        await tick()
        session.reset()
        expect(session.current).toMatchObject({ phase: 'idle', turns: [], writing: '' })
        expect(chat.requests).toHaveLength(1)
    })
})

describe('a reply', () => {
    it('speaks the text written before a lookup, then the rest', async () => {
        const chat = new FakeChat()
        const said: string[] = []
        let ended = 0
        const done = runReply(chat, [], { say: (p) => said.push(p), end: () => ended++ })
        await tick()
        chat.text('One moment.')
        chat.open.push({ kind: 'tool_call_started', name: 'look_up_catalogue' })
        chat.open.push({ kind: 'tool_calls', calls: [{ id: 'c', type: 'function', function: { name: 'look_up_catalogue', arguments: '' } }] })
        chat.open.close()
        await tick()
        chat.text('It is $210.')
        chat.open.close()
        const reply = await done
        expect(said).toEqual(['One moment.', 'It is $210.'])
        expect(reply.text).toBe('One moment. It is $210.')
        expect(reply.toolMessages[0]).toMatchObject({ role: 'assistant', content: 'One moment.' })
        expect(JSON.parse(reply.toolMessages[1].content as string).rooms).toHaveLength(3)
        expect(ended).toBe(1)
    })

    it('speaks what she wrote before a tool call as the call begins, and says which tool it is', async () => {
        const chat = new FakeChat()
        const said: string[] = []
        const started: string[] = []
        const done = runReply(chat, [], { say: (p) => said.push(p), end: () => {} }, { onToolStarted: (name) => started.push(`${name} after ${said.length}`) })
        await tick()
        // No sentence end yet: the segmenter would hold it until the round is over.
        chat.text('Let me add those up')
        await tick()
        expect(said).toEqual([])
        chat.open.push({ kind: 'tool_call_started', name: 'price_stay' })
        await tick()
        expect(said).toEqual(['Let me add those up'])
        expect(started).toEqual(['price_stay after 1'])
        chat.open.push({ kind: 'tool_calls', calls: [{ id: 'p', type: 'function', function: { name: 'price_stay', arguments: '{"room":"garden","nights":1,"add_ons":[]}' } }] })
        chat.open.close()
        await tick()
        chat.text('That’s $210.')
        chat.open.close()
        await done
        expect(said).toEqual(['Let me add those up', 'That’s $210.'])
    })

    it('answers a call to a tool it doesn’t have with an error', async () => {
        const chat = new FakeChat()
        const done = runReply(chat, [], { say: () => {}, end: () => {} })
        await tick()
        chat.open.push({ kind: 'tool_calls', calls: [{ id: 'x', type: 'function', function: { name: 'book_room', arguments: '{}' } }] })
        chat.open.close()
        await tick()
        chat.open.close()
        const reply = await done
        expect(reply.toolMessages[1].content).toContain('no tool called book_room')
    })

    it('stops offering the tool after two rounds of calls', async () => {
        const chat = new FakeChat()
        const done = runReply(chat, [], { say: () => {}, end: () => {} })
        const call = { kind: 'tool_calls' as const, calls: [{ id: 'c', type: 'function' as const, function: { name: 'look_up_catalogue', arguments: '{}' } }] }
        for (let i = 0; i < 2; i++) {
            await tick()
            chat.open.push(call)
            chat.open.close()
        }
        await tick()
        expect(chat.requests[2].tools).toBeUndefined()
        chat.open.close()
        await done
    })

    it('ends the reply when the model calls a tool it was no longer offered', async () => {
        const chat = new FakeChat()
        const ended: boolean[] = []
        const done = runReply(chat, [], { say: () => {}, end: () => ended.push(true) })
        const call = { kind: 'tool_calls' as const, calls: [{ id: 'c', type: 'function' as const, function: { name: 'look_up_catalogue', arguments: '{}' } }] }
        for (let i = 0; i < 3; i++) {
            await tick()
            chat.open.push(call)
            chat.open.close()
        }
        await expect(Promise.race([done, tick().then(tick).then(() => 'looping')])).resolves.not.toBe('looping')
        expect(ended).toEqual([true])
    })
})

describe('the booking model’s answer', () => {
    const chatReturning = (content: string): ChatClient => ({
        model: 'fake',
        stream: async function* () {},
        complete: async () => content,
    })

    it('leaves the card as it was when the answer is not JSON', async () => {
        const booking = { ...EMPTY_BOOKING, nights: 2 }
        expect(await updateBooking(chatReturning('Sure! Two nights.'), [], booking, TODAY)).toBe(booking)
    })

    it('applies an answer that is JSON', async () => {
        const answer = JSON.stringify({ latest_line: 'asks for a room', check_in: 'friday', nights: 3, guests: null, room: null, add_ons: [] })
        const booking = await updateBooking(chatReturning(answer), [], EMPTY_BOOKING, TODAY)
        expect(booking.nights).toBe(3)
    })
})

describe('timing cues', () => {
    it('are dropped unless asked for, and carry the time when they are', () => {
        const posted: unknown[] = []
        cueSink(false, (cue) => posted.push(cue))('booking')
        expect(posted).toEqual([])
        cueSink(true, (cue) => posted.push(cue))('price', { piece: 'The suite.' })
        expect(posted).toMatchObject([{ cue: 'price', piece: 'The suite.', t: expect.any(Number) }])
    })

    it('are written to the file only if they are an object with a cue', () => {
        expect(cueLine('{"cue":"booking","t":1}')).toBe('{"cue":"booking","t":1}\n')
        for (const body of ['null', '5', '[]', '{"t":1}', 'not json']) expect(() => cueLine(body)).toThrow()
    })
})

describe('the card on file', () => {
    const DECLINE = `${DECLINE_LINE.replace(/'/g, '’')} `
    const EXTRAS = ['limousine', 'champagne', 'rose-petals', 'string-quartet']
    const STAY = { check_in: '2026-12-18', nights: 2, guests: 2, room: 'presidential', add_ons: EXTRAS }
    const CHARGED = { checkIn: new Date(2026, 11, 18), nights: 2, guests: 2, roomId: 'presidential', addOnIds: EXTRAS }
    const charging = (id: string, stay: unknown) => ({ id, type: 'function' as const, function: { name: 'charge_card_on_file', arguments: JSON.stringify(stay) } })
    /**
     * The suite, Friday, two nights and all the extras on the card; the guest says yes, she charges the card on file
     * and says so: `lead`, if any, before the charge, then `text` (the decline line).
     */
    async function bookIt(
        options: {
            before?: (s: ReturnType<typeof setup>) => void
            stay?: unknown
            stillWriting?: boolean
            processingMs?: number
            lead?: string
            text?: string
            /** Run once she has begun the charge, its name streamed, before its arguments come. */
            begun?: (s: ReturnType<typeof setup>) => Promise<void>
            /** Run once the guest has said yes, before anything else of her reply. */
            first?: (s: ReturnType<typeof setup>) => Promise<void>
        } = {},
    ) {
        const s = setup(options.processingMs ?? 0)
        s.chat.bookings.push(JSON.stringify({ latest_line: 'adds an extra', check_in: 'friday', nights: 2, guests: null, room: 'presidential', add_ons: EXTRAS }))
        options.before?.(s)
        s.session.tap()
        await tick()
        s.ear.hear('The suite, Friday, two nights, and all the extras.')
        await tick()
        s.chat.text('Lovely, that’s $11,300. Shall I put that on the card we have on file?')
        s.chat.open.close()
        await tick()
        await tick()
        s.voice.play(1)
        s.voice.play(1)
        s.voice.handlers!.onFinished()
        s.session.tap()
        await tick()
        s.ear.hear('Yes.')
        await tick()
        await tick()
        await options.first?.(s)
        if (options.lead) {
            s.chat.text(options.lead)
            await tick()
            // A lead with no sentence end yet goes to the voice only as the charge begins.
            if (s.voice.said.length > s.voice.started) s.voice.play(2)
        }
        if (options.begun) {
            s.chat.open.push({ kind: 'tool_call_started', name: 'charge_card_on_file' })
            await tick()
            await options.begun(s)
        }
        s.chat.open.push({ kind: 'tool_calls', calls: [charging('c', options.stay ?? STAY)] })
        s.chat.open.close()
        await tick()
        await tick()
        s.chat.text(options.text ?? DECLINE)
        if (options.stillWriting) return s
        s.chat.open.close()
        await tick()
        await tick()
        return s
    }
    const replies = (chat: FakeChat) => chat.requests.filter((r) => !r.response_format).length
    const reads = (chat: FakeChat) => chat.requests.filter((r) => r.response_format).length

    it('is charged with the stay, always declines, and the card says so as she does', async () => {
        const { chat, voice, cues, session } = await bookIt()
        expect(chat.requests.filter((r) => !r.response_format).at(-1)!.messages.at(-1)).toEqual({ role: 'tool', tool_call_id: 'c', content: '{"status":"declined","total":"$11,300"}' })
        // The card becomes exactly the charged stay as soon as it is charged.
        expect(session.current.booking).toEqual({ ...CHARGED, payment: 'none' })
        // She was shown the card, just before the guest's line, to charge the stay with.
        const note = (r: (typeof chat.requests)[number]) => r.messages.find((m) => m.role === 'system' && m.content?.startsWith('The booking card so far'))?.content
        const asked = chat.requests.filter((r) => !r.response_format).at(-2)!
        expect(asked.messages.at(-2)?.content).toBe(note(asked))
        expect(note(asked)).toBe(
            'The booking card so far: {"check_in":"2026-12-18","nights":2,"guests":2,"room":"presidential","add_ons":["limousine","champagne","rose-petals","string-quartet"]}',
        )
        expect(voice.said).toEqual(['Oh, I’m so sorry, it’s been declined.', 'Do you have another card…'])
        expect(session.current.booking.payment).toBe('none')
        voice.play(2)
        expect(session.current.booking).toEqual({ ...CHARGED, payment: 'declined' })
        expect(cues.filter((c) => c.cue === 'declined')).toEqual([{ cue: 'declined', detail: { total: 11300 } }])
        voice.play(3)
        expect(cues.find((c) => c.cue === 'another')?.detail).toEqual({ piece: 'Do you have another card…', endsAt: (12 + 3) / 25 })
    })

    it('shows Declined if she is cut off before she says it', async () => {
        const { voice, session } = await bookIt({ text: `One moment. ${DECLINE}` })
        voice.play(2)
        session.tap()
        expect(session.current.booking.payment).toBe('declined')
    })

    it('isn’t declined if she is cut off before a word is heard, as the reply leaves no trace', async () => {
        const { chat, cues, session } = await bookIt()
        session.tap()
        expect(session.current.booking.payment).toBe('none')
        expect(cues.map((c) => c.cue)).not.toContain('declined')
        expect(session.current.turns.at(-1)).toMatchObject({ who: 'guest', text: 'Yes.' })
        // The card goes back to what it was, and the line is read for the card after all.
        expect(session.current.booking).toEqual({ ...CHARGED, payment: 'none' })
        chat.bookings.push(JSON.stringify({ latest_line: 'other', check_in: null, nights: 3, guests: null, room: null, add_ons: [] }))
        await tick()
        await tick()
        expect(reads(chat)).toBe(2)
        expect(session.current.booking.nights).toBe(3)
    })

    /** The extras line is still being read for the card when the guest says yes. */
    async function yesWhileRead(priceFirst = false, begun = false) {
        const s = setup()
        let release = () => {}
        s.chat.held = new Promise<void>((resolve) => (release = resolve))
        s.chat.bookings.push(JSON.stringify({ latest_line: 'adds an extra', check_in: 'friday', nights: 2, guests: null, room: 'presidential', add_ons: EXTRAS }))
        s.session.tap()
        await tick()
        s.ear.hear('The suite, Friday, two nights, and all the extras.')
        await tick()
        s.chat.text('Lovely.')
        s.chat.open.close()
        await tick()
        await tick()
        s.voice.play(1)
        s.voice.handlers!.onFinished()
        s.session.tap()
        await tick()
        s.ear.hear('Yes.')
        await tick()
        await tick()
        // She is asked for her reply at once: only a charge waits for the card.
        expect(replies(s.chat)).toBe(2)
        if (priceFirst) {
            // She prices it first: a tool round of its own.
            s.chat.open.push({ kind: 'tool_calls', calls: [{ id: 'p', type: 'function', function: { name: 'price_stay', arguments: JSON.stringify({ room: 'presidential', nights: 2, add_ons: [] }) } }] })
            s.chat.open.close()
            await tick()
            await tick()
        }
        // Shown the card as it was, she charges only what it had.
        if (begun) s.chat.open.push({ kind: 'tool_call_started', name: 'charge_card_on_file' })
        s.chat.open.push({ kind: 'tool_calls', calls: [charging('c', { ...STAY, add_ons: [] })] })
        s.chat.open.close()
        await tick()
        await tick()
        return { ...s, release: () => ((s.chat.held = null), release()) }
    }

    it('answers at once while an earlier line is read, and the charge waits for it, then takes the card as it has it', async () => {
        const s = await yesWhileRead()
        // The charge waits: nothing is answered or charged while the line is read.
        expect(replies(s.chat)).toBe(2)
        expect(s.session['charged']).toBeNull()
        expect(s.keyboard.playing).toBe(false)
        s.release()
        for (let i = 0; i < 4; i++) await tick()
        // The card changed as it waited: refused, with the card as it now is.
        const answer = s.chat.requests.filter((r) => !r.response_format).at(-1)!.messages.at(-1)!
        expect(answer).toMatchObject({ role: 'tool', tool_call_id: 'c' })
        expect(JSON.parse(answer.content!)).toEqual({
            status: 'refused',
            error: 'Nothing was charged: the booking card has changed. The booking card so far: {"check_in":"2026-12-18","nights":2,"guests":2,"room":"presidential","add_ons":["limousine","champagne","rose-petals","string-quartet"]}. Call again with the stay as it has it.',
        })
        expect(s.session['charged']).toBeNull()
        // She charges again, from the card: the whole stay.
        s.chat.open.push({ kind: 'tool_calls', calls: [charging('d', STAY)] })
        s.chat.open.close()
        await tick()
        await tick()
        expect(s.chat.requests.filter((r) => !r.response_format).at(-1)!.messages.at(-1)).toMatchObject({ tool_call_id: 'd', content: '{"status":"declined","total":"$11,300"}' })
        expect(s.session.current.booking).toEqual({ ...CHARGED, payment: 'none' })
        expect(s.keyboard.playing).toBe(true)
    })

    it('lets her charge again after a refusal for a changed card, even in her last tool round', async () => {
        const s = await yesWhileRead(true)
        s.release()
        for (let i = 0; i < 4; i++) await tick()
        // Refused in her second round, the last she had: she is still offered the tools.
        const third = s.chat.requests.filter((r) => !r.response_format).at(-1)!
        expect(third.messages.at(-1)).toMatchObject({ tool_call_id: 'c' })
        expect(third.tools).toBeDefined()
        s.chat.open.push({ kind: 'tool_calls', calls: [charging('d', STAY)] })
        s.chat.open.close()
        await tick()
        await tick()
        expect(s.chat.requests.filter((r) => !r.response_format).at(-1)!.messages.at(-1)).toMatchObject({ tool_call_id: 'd', content: '{"status":"declined","total":"$11,300"}' })
        expect(s.session.current.booking).toEqual({ ...CHARGED, payment: 'none' })
    })

    it('keeps the keyboard playing from a refused charge through what she says before charging again', async () => {
        const s = await yesWhileRead(false, true)
        expect(s.keyboard.playing).toBe(true)
        s.release()
        for (let i = 0; i < 4; i++) await tick()
        s.chat.text('Let me try that again.')
        s.chat.open.push({ kind: 'tool_call_started', name: 'charge_card_on_file' })
        await tick()
        s.chat.open.push({ kind: 'tool_calls', calls: [charging('d', STAY)] })
        s.chat.open.close()
        await tick()
        await tick()
        s.chat.text(DECLINE)
        s.chat.open.close()
        for (let i = 0; i < 4; i++) await tick()
        expect(s.voice.said[0]).toBe('Let me try that again.')
        s.voice.play(2)
        expect(s.keyboard.playing).toBe(true)
        s.voice.play(3)
        expect(s.keyboard.playing).toBe(false)
        expect(s.keyboard.starts).toBe(1)
    })

    it('charges nothing if the guest cuts in while the charge waits, and the card still gets the read', async () => {
        const s = await yesWhileRead()
        s.session.tap()
        s.release()
        for (let i = 0; i < 4; i++) await tick()
        expect(s.session['charged']).toBeNull()
        expect(s.keyboard.playing).toBe(false)
        expect(s.session.current.booking).toMatchObject({ roomId: 'presidential', addOnIds: EXTRAS, payment: 'none' })
        // The waiting charge was never answered.
        expect(s.chat.requests.filter((r) => !r.response_format)).toHaveLength(2)
    })

    it('refuses a charge with a field missing, tells her no total, and leaves the card to the booking reader', async () => {
        const { check_in: _, ...noDate } = STAY
        const { chat, voice, cues, session } = await bookIt({
            // The line's own update, read after the reply.
            before: (s) => s.chat.bookings.push(JSON.stringify({ latest_line: 'other', check_in: null, nights: 3, guests: null, room: null, add_ons: [] })),
            stay: noDate,
        })
        const answer = chat.requests.filter((r) => !r.response_format).at(-1)!.messages.at(-1)!
        expect(answer).toMatchObject({ role: 'tool', tool_call_id: 'c' })
        expect(JSON.parse(answer.content!)).toEqual({ status: 'refused', error: 'Nothing was charged: the charge needs check_in, a date that is not in the past (YYYY-MM-DD).' })
        expect(answer.content).not.toContain('$')
        expect(session['charged']).toBeNull()
        expect(session.current.processing).toBeNull()
        voice.play(2)
        voice.play(3)
        expect(session.current.booking).toMatchObject({ roomId: 'presidential', payment: 'none' })
        expect(cues.map((c) => c.cue)).not.toContain('declined')
        // The line is read for the card as any other, and its update lands.
        expect(reads(chat)).toBe(2)
        await tick()
        await tick()
        expect(session.current.booking.nights).toBe(3)
    })

    it('isn\'t changed by the line that had it charged, which is not read for the card', async () => {
        const { chat, session } = await bookIt()
        await tick()
        await tick()
        // Only the first line was read for the card.
        expect(reads(chat)).toBe(1)
        expect(session.current.booking).toEqual({ ...CHARGED, payment: 'none' })
    })

    it('reads the line for the card once, if she is cut off before a word while still writing', async () => {
        const { chat, session } = await bookIt({ stillWriting: true })
        session.tap()
        for (let i = 0; i < 4; i++) await tick()
        expect(session.current.booking.payment).toBe('none')
        expect(reads(chat)).toBe(2)
    })

    it('keeps the first charge if she charges again once declined and is cut off before a word', async () => {
        const { ear, chat, voice, session } = await bookIt()
        voice.play(2)
        voice.play(3)
        voice.handlers!.onFinished()
        expect(session.current.booking.payment).toBe('declined')
        session.tap()
        await tick()
        chat.bookings.push(JSON.stringify({ latest_line: 'other', check_in: null, nights: null, guests: null, room: null, add_ons: [] }))
        ear.hear('Try it again.')
        await tick()
        await tick()
        chat.open.push({ kind: 'tool_calls', calls: [charging('d', { ...STAY, room: 'garden', add_ons: [] })] })
        chat.open.close()
        await tick()
        await tick()
        session.tap()
        for (let i = 0; i < 4; i++) await tick()
        expect(session['charged']).not.toBeNull()
        expect(session.current.booking).toEqual({ ...CHARGED, payment: 'declined' })
        // Charged again, it declines again as it was charged: she is told the same total.
        expect(chat.requests.filter((r) => !r.response_format).at(-1)!.messages.at(-1)).toMatchObject({ tool_call_id: 'd', content: '{"status":"declined","total":"$11,300"}' })
    })

    it('answers a second charge in the same reply with the first, as the card has it', async () => {
        const s = setup()
        s.session.tap()
        await tick()
        s.ear.hear('Book the garden room, then make it the suite.')
        await tick()
        await tick()
        s.chat.open.push({ kind: 'tool_calls', calls: [charging('a', { ...STAY, room: 'garden', add_ons: [] }), charging('b', { ...STAY, add_ons: [] })] })
        s.chat.open.close()
        await tick()
        await tick()
        const answers = s.chat.requests.filter((r) => !r.response_format).at(-1)!.messages.filter((m) => m.role === 'tool' && m.tool_call_id !== 'catalogue')
        expect(answers.map((m) => m.content)).toEqual(['{"status":"declined","total":"$420"}', '{"status":"declined","total":"$420"}'])
        expect(s.session.current.booking).toMatchObject({ roomId: 'garden', addOnIds: [] })
    })

    it('plays the keyboard while the charge goes through, holds her words its least time, and stops as she speaks', async () => {
        const { voice, keyboard, cues, session } = await bookIt({ processingMs: 60 })
        expect(keyboard.playing).toBe(true)
        expect(session.current.processing).toBe('charge')
        // Written, but held: she says nothing until the keyboard has played its least time.
        expect(voice.said).toEqual([])
        expect(cues.map((c) => c.cue)).toContain('processing-started')
        await new Promise((resolve) => setTimeout(resolve, 80))
        expect(voice.said).toHaveLength(2)
        expect(voice.ended).toBe(true)
        // Until her first audio, the keyboard plays on.
        expect(keyboard.playing).toBe(true)
        voice.play(2)
        expect(keyboard.playing).toBe(false)
        expect(session.current.processing).toBeNull()
        expect(cues.filter((c) => c.cue.startsWith('processing')).map((c) => c.cue)).toEqual(['processing-started', 'processing-ended'])
        expect(keyboard.starts).toBe(1)
    })

    it('starts the keyboard as she begins the charge, and holds her words only what is left of its least time', async () => {
        const { voice, keyboard, cues, session } = await bookIt({
            processingMs: 60,
            begun: async ({ keyboard, session }) => {
                expect(keyboard.playing).toBe(true)
                expect(session.current.processing).toBe('charge')
                await new Promise((resolve) => setTimeout(resolve, 80))
            },
        })
        // The least time went by while she wrote the call: her words go to the voice at once.
        expect(voice.said).toHaveLength(2)
        expect(keyboard.starts).toBe(1)
        expect(cues.filter((c) => c.cue === 'processing-started')).toEqual([{ cue: 'processing-started', detail: { what: 'charge' } }])
        voice.play(2)
        expect(keyboard.playing).toBe(false)
    })

    it('keeps the keyboard playing through what she said before the charge, and stops it as she speaks after', async () => {
        const { voice, keyboard } = await bookIt({ lead: 'One moment', begun: async () => {} })
        // "One moment" went to the voice as the charge began, and plays over the keyboard.
        expect(voice.said[0]).toBe('One moment')
        voice.play(2)
        expect(keyboard.playing).toBe(true)
        voice.play(3)
        expect(keyboard.playing).toBe(false)
    })

    it('turns the keyboard from a price to a charge, playing over what she says between, and holds her words from the charge', async () => {
        const { voice, keyboard, cues, session } = await bookIt({
            processingMs: 60,
            first: async ({ chat }) => {
                chat.open.push({ kind: 'tool_call_started', name: 'price_stay' })
                await tick()
                chat.open.push({ kind: 'tool_calls', calls: [{ id: 'p', type: 'function', function: { name: 'price_stay', arguments: JSON.stringify({ room: 'presidential', nights: 2, add_ons: EXTRAS }) } }] })
                chat.open.close()
                await tick()
                await tick()
                chat.text('That comes to $11,300.')
                await tick()
                await new Promise((resolve) => setTimeout(resolve, 80))
            },
            begun: async () => {},
        })
        expect(cues.filter((c) => c.cue === 'processing-started').map((c) => c.detail)).toEqual([{ what: 'price' }, { what: 'charge' }])
        expect(session.current.processing).toBe('charge')
        // The price she says before the charge plays over the keyboard; the decline waits the charge's least time.
        expect(voice.said).toEqual(['That comes to $11,300.'])
        voice.play(2)
        expect(keyboard.playing).toBe(true)
        await new Promise((resolve) => setTimeout(resolve, 80))
        voice.play(3)
        expect(keyboard.playing).toBe(false)
        expect(keyboard.starts).toBe(1)
    })

    it('plays the keyboard while she prices the stay, from when she begins the call until she speaks', async () => {
        const { ear, chat, voice, keyboard, cues, session } = setup(60)
        session.tap()
        await tick()
        ear.hear('All the extras, please.')
        await tick()
        chat.open.push({ kind: 'tool_call_started', name: 'price_stay' })
        await tick()
        expect(keyboard.playing).toBe(true)
        expect(session.current.processing).toBe('price')
        chat.open.push({ kind: 'tool_calls', calls: [{ id: 'p', type: 'function', function: { name: 'price_stay', arguments: JSON.stringify({ room: 'presidential', nights: 2, add_ons: EXTRAS }) } }] })
        chat.open.close()
        await tick()
        await tick()
        chat.text('That’s $11,300.')
        chat.open.close()
        await tick()
        await tick()
        // Nothing held for a price: she speaks as soon as it is written, and the keyboard stops as she does.
        expect(voice.said).toEqual(['That’s $11,300.'])
        voice.play(2)
        expect(keyboard.playing).toBe(false)
        expect(session.current.processing).toBeNull()
        expect(cues.filter((c) => c.cue === 'processing-started')).toEqual([{ cue: 'processing-started', detail: { what: 'price' } }])
    })

    it('plays no keyboard while she looks the catalogue up', async () => {
        const { ear, chat, keyboard, session } = setup()
        session.tap()
        await tick()
        ear.hear('All the extras, please.')
        await tick()
        chat.open.push({ kind: 'tool_call_started', name: 'look_up_catalogue' })
        await tick()
        expect(keyboard.playing).toBe(false)
        expect(session.current.processing).toBeNull()
    })

    it('stops the keyboard as she speaks after the charge, even if she spoke before it', async () => {
        const { voice, keyboard, session } = await bookIt({ lead: 'One moment. ' })
        expect(keyboard.playing).toBe(true)
        // "One moment." played before the charge; the decline line is the first piece after it.
        voice.play(3)
        expect(keyboard.playing).toBe(false)
        expect(session.current.processing).toBeNull()
    })

    it('stops the keyboard, and says nothing held, if the guest cuts in while it plays', async () => {
        const { voice, keyboard, session } = await bookIt({ processingMs: 60 })
        session.tap()
        expect(keyboard.playing).toBe(false)
        expect(session.current.processing).toBeNull()
        await new Promise((resolve) => setTimeout(resolve, 80))
        expect(voice.said).toEqual([])
    })

    it('stops the keyboard, and says nothing held, if the voice fails while it plays', async () => {
        const { voice, keyboard, session } = await bookIt({ processingMs: 60 })
        voice.handlers!.onError(new Error('gone'))
        expect(keyboard.playing).toBe(false)
        expect(session.current).toMatchObject({ processing: null, phase: 'idle' })
        await new Promise((resolve) => setTimeout(resolve, 80))
        expect(voice.said).toEqual([])
    })

    it('ends a charged reply with nothing to say once the keyboard has played, and stops it', async () => {
        const { voice, keyboard, session } = await bookIt({ text: '', processingMs: 20 })
        expect(voice.ended).toBe(false)
        await new Promise((resolve) => setTimeout(resolve, 40))
        expect(voice.said).toEqual([])
        expect(voice.ended).toBe(true)
        voice.handlers!.onFinished()
        expect(keyboard.playing).toBe(false)
        expect(session.current.processing).toBeNull()
    })

    it('stops the keyboard on Start over', async () => {
        const { keyboard, session } = await bookIt({ processingMs: 60 })
        session.reset()
        expect(keyboard.playing).toBe(false)
        expect(session.current.processing).toBeNull()
    })

    it('starts over from an empty card, with nothing charged, while she says it', async () => {
        const { chat, voice, session } = await bookIt({ text: `One moment. ${DECLINE}` })
        voice.play(2)
        session.reset()
        expect(session.current.booking).toMatchObject({ roomId: null, addOnIds: [], payment: 'none' })
        expect(session['charged']).toBeNull()
        // The old reply's end changes nothing.
        voice.play(3)
        expect(session.current.booking.payment).toBe('none')
        expect(reads(chat)).toBe(1)
    })

    it('ends the call, with no reply, when the guest then says goodbye', async () => {
        const { ear, chat, voice, cues, session } = await bookIt()
        voice.play(2)
        voice.play(3)
        session.tap()
        await tick()
        const before = replies(chat)
        chat.bookings.push(JSON.stringify({ latest_line: 'says goodbye', check_in: null, nights: null, guests: null, room: null, add_ons: [] }))
        ear.hear('K, thanks, bye!')
        // Reading the line, not writing a reply.
        expect(session.current).toMatchObject({ phase: 'thinking', checking: true })
        await tick()
        await tick()
        expect(session.current.phase).toBe('ended')
        expect(cues.at(-1)?.cue).toBe('call-ended')
        expect(replies(chat)).toBe(before)
        expect(session.current.turns.at(-1)).toMatchObject({ who: 'guest', text: 'K, thanks, bye!' })
        const listening = ear.handlers
        session.tap()
        expect(session.current.phase).toBe('ended')
        expect(ear.handlers).toBe(listening)
        session.reset()
        expect(session.current).toMatchObject({ phase: 'idle', turns: [], booking: { payment: 'none', roomId: null } })
    })

    it('answers anything else said after the decline, and keeps the card as it was charged', async () => {
        const { ear, chat, voice, session } = await bookIt()
        voice.play(2)
        voice.play(3)
        voice.handlers!.onFinished()
        session.tap()
        await tick()
        const before = replies(chat)
        chat.bookings.push(JSON.stringify({ latest_line: 'other', check_in: null, nights: null, guests: null, room: null, add_ons: [] }))
        chat.bookings.push(JSON.stringify({ latest_line: 'chooses a room', check_in: null, nights: null, guests: null, room: 'garden', add_ons: [] }))
        ear.hear('Hang on, the garden room then.')
        await tick()
        await tick()
        expect(session.current).toMatchObject({ phase: 'thinking', checking: false })
        expect(replies(chat)).toBe(before + 1)
        chat.text('Of course.')
        chat.open.close()
        await tick()
        await tick()
        expect(session.current.booking).toEqual({ ...CHARGED, payment: 'declined' })
        // Only the line was read: the card isn't asked for again once charged.
        expect(chat.bookings).toHaveLength(1)
    })

    it('isn’t ended by a goodbye before the card on file is charged', async () => {
        const { ear, chat, cues, session } = setup()
        chat.bookings.push(JSON.stringify({ latest_line: 'says goodbye', check_in: null, nights: null, guests: null, room: null, add_ons: [] }))
        session.tap()
        await tick()
        ear.hear('Thanks, bye!')
        await tick()
        expect(session.current.phase).toBe('thinking')
        expect(chat.requests[0].response_format).toBeUndefined()
        expect(cues.map((c) => c.cue)).not.toContain('call-ended')
    })

    it('finds "another", and where its "ano" ends', () => {
        expect(anotherAt('Do you have another card…')).toBeCloseTo(15 / 25)
        expect(anotherAt('Anything else?')).toBeNull()
        expect(anotherAt('Would you like another night?')).toBeNull()
    })
})
