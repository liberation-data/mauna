import { describe, expect, it } from 'vitest'
import type { ChatClient, ChatEvent, ChatRequest } from '../src/chat.ts'
import { EMPTY_BOOKING, total } from '../src/booking.ts'
import { DECLINE_LINE } from '../src/prompts.ts'
import { cueLine, cueSink } from '../src/cues.ts'
import type { CueName } from '../src/cues.ts'
import { runReply, updateBooking } from '../src/reply.ts'
import { anotherAt, Session, suitePriceAt } from '../src/session.ts'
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
    /** The next piece starts playing, at `at`. */
    play(at: number) {
        const i = this.started++
        this.handlers!.onPieceStart(this.said[i], i, at)
    }
}

function setup() {
    const ear = new FakeEar()
    const voice = new FakeVoice()
    const chat = new FakeChat()
    const cues: { cue: CueName; detail?: Record<string, unknown> }[] = []
    const session = new Session({ ear, voice, chat, today: () => TODAY, cue: (cue, detail) => cues.push({ cue, detail }) })
    return { ear, voice, chat, cues, session }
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

    it('asks the model to look the catalogue up first, until it has', async () => {
        const { ear, voice, chat, session } = setup()
        session.tap()
        await tick()
        ear.hear('A room?')
        await tick()
        expect(chat.requests[0].tool_choice).toBe('required')
        chat.open.push({ kind: 'tool_calls', calls: [{ id: 'c', type: 'function', function: { name: 'look_up_catalogue', arguments: '{}' } }] })
        chat.open.close()
        await tick()
        expect(chat.requests[1].tool_choice).toBe('auto')
        expect(chat.requests[1].messages.at(-1)).toMatchObject({ role: 'tool', tool_call_id: 'c' })
        chat.text('Yes.')
        chat.open.close()
        await tick()
        voice.play(2000)
        voice.handlers!.onFinished()
        session.tap()
        await tick()
        ear.hear('And?')
        await tick()
        expect(chat.requests.at(-1)!.tool_choice).toBe('auto')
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
        // The model is asked to look the catalogue up again: the cut-off reply's lookup was dropped.
        ear.hear('Hi')
        await tick()
        expect(chat.requests.at(-1)!.tool_choice).toBe('required')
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
        const done = runReply(chat, [], { say: (p) => said.push(p), end: () => ended++ }, { lookUpFirst: true })
        await tick()
        chat.text('One moment.')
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
    const DECLINE = `Lovely, that’s $11,300. ${DECLINE_LINE.replace(/'/g, '’')} `
    const STAY = { check_in: '2026-12-18', nights: 2, guests: 2, room: 'presidential', add_ons: ['limousine', 'champagne', 'rose-petals', 'string-quartet'] }
    const CHARGED = { checkIn: new Date(2026, 11, 18), nights: 2, guests: 2, roomId: 'presidential', addOnIds: STAY.add_ons }
    /** Two nights in the suite on the card; the guest asks for the extras, she charges the card on file and says so. */
    async function bookIt(beforeFirstLine?: (s: ReturnType<typeof setup>) => void, stay: unknown = STAY, stillWriting = false) {
        const s = setup()
        s.chat.bookings.push(JSON.stringify({ latest_line: 'chooses a room', check_in: 'friday', nights: 2, guests: null, room: 'presidential', add_ons: ['limousine'] }))
        beforeFirstLine?.(s)
        s.session.tap()
        await tick()
        s.ear.hear('The suite, Friday, two nights, and the limousine.')
        await tick()
        s.chat.text('Splendid.')
        s.chat.open.close()
        await tick()
        await tick()
        s.voice.play(1)
        s.voice.handlers!.onFinished()
        s.session.tap()
        await tick()
        s.ear.hear('And add all the extras.')
        await tick()
        s.chat.open.push({ kind: 'tool_calls', calls: [{ id: 'c', type: 'function', function: { name: 'charge_card_on_file', arguments: JSON.stringify(stay) } }] })
        s.chat.open.close()
        await tick()
        await tick()
        s.chat.text(DECLINE)
        if (stillWriting) return s
        s.chat.open.close()
        await tick()
        await tick()
        return s
    }
    const replies = (chat: FakeChat) => chat.requests.filter((r) => !r.response_format).length

    it('is charged with the stay, gives the total, always declines, and the card says so as she does', async () => {
        const { chat, voice, cues, session } = await bookIt()
        expect(chat.requests.filter((r) => !r.response_format).at(-1)!.messages.at(-1)).toEqual({ role: 'tool', tool_call_id: 'c', content: '{"status":"declined","total":"$11,300"}' })
        // The card becomes exactly the charged stay as soon as it is charged.
        expect(session.current.booking).toEqual({ ...CHARGED, payment: 'none' })
        // She was shown the card, to charge the stay with.
        const note = (r: (typeof chat.requests)[number]) => r.messages.find((m) => m.role === 'system' && m.content?.startsWith('The booking card so far'))?.content
        const [charging, after] = chat.requests.filter((r) => !r.response_format).slice(-2)
        // Just before the guest's line; and, the next round, the card as charged.
        expect(charging.messages.at(-2)?.content).toBe(note(charging))
        expect(note(after)).toContain('"add_ons":["limousine","champagne","rose-petals","string-quartet"]')
        expect(note(charging)).toBe(
            'The booking card so far: {"check_in":"2026-12-18","nights":2,"guests":2,"room":"presidential","add_ons":["limousine"]}',
        )
        expect(cues.filter((c) => c.cue === 'booking').at(-1)).toMatchObject({ detail: { addOnIds: STAY.add_ons } })
        expect(voice.said).toEqual([
            'Lovely, that’s $11,300.',
            'I’ll put that through on the card we have on file…',
            'Oh, I’m so sorry, it’s been declined.',
            'Do you have another card…',
        ])
        voice.play(2)
        voice.play(3)
        expect(session.current.booking.payment).toBe('none')
        voice.play(4)
        expect(session.current.booking).toMatchObject({ roomId: 'presidential', addOnIds: STAY.add_ons, payment: 'declined' })
        expect(cues.filter((c) => c.cue === 'declined')).toEqual([{ cue: 'declined', detail: { total: 11300 } }])
        voice.play(5)
        expect(cues.find((c) => c.cue === 'another')?.detail).toEqual({ piece: 'Do you have another card…', endsAt: (12 + 3) / 25 })
    })

    it('shows Declined if she is cut off before she says it', async () => {
        const { voice, session } = await bookIt()
        voice.play(2)
        session.tap()
        expect(session.current.booking.payment).toBe('declined')
    })

    it('isn’t declined if she is cut off before a word is heard, as the reply leaves no trace', async () => {
        const { chat, cues, session } = await bookIt()
        session.tap()
        expect(session.current.booking.payment).toBe('none')
        expect(cues.map((c) => c.cue)).not.toContain('declined')
        expect(session.current.turns.at(-1)).toMatchObject({ who: 'guest', text: 'And add all the extras.' })
        // The card goes back to what it was, and the line is read for the card after all.
        expect(session.current.booking).toEqual({ ...CHARGED, addOnIds: ['limousine'], payment: 'none' })
        chat.bookings.push(JSON.stringify({ latest_line: 'adds an extra', check_in: null, nights: null, guests: null, room: null, add_ons: ['champagne'] }))
        await tick()
        await tick()
        expect(chat.requests.filter((r) => r.response_format)).toHaveLength(2)
        expect(session.current.booking.addOnIds).toEqual(['limousine', 'champagne'])
    })

    it('stays exactly as charged when an earlier line\'s update lands after the charge', async () => {
        let release = () => {}
        const stay = { ...STAY, check_in: '2026-12-19', add_ons: ['champagne'] }
        const { chat, voice, cues, session } = await bookIt(({ chat }) => {
            chat.held = new Promise<void>((resolve) => (release = resolve))
        }, stay)
        // The first line's update (Friday, the limousine) is still out when she charges Saturday and the champagne.
        const charged = { checkIn: new Date(2026, 11, 19), nights: 2, guests: 2, roomId: 'presidential', addOnIds: ['champagne'] }
        expect(session.current.booking).toEqual({ ...charged, payment: 'none' })
        for (let i = 0; i < 3; i++) voice.play(2 + i)
        chat.held = null
        release()
        await tick()
        await tick()
        // No added extra, no changed date.
        expect(session.current.booking).toEqual({ ...charged, payment: 'declined' })
        expect(cues.filter((c) => c.cue === 'declined')).toEqual([{ cue: 'declined', detail: { total: 2 * 4800 + 350 } }])
    })

    it('refuses a charge with a field missing, tells her no total, and leaves the card to the booking reader', async () => {
        const { check_in: _, ...noDate } = STAY
        const { chat, voice, cues, session } = await bookIt((s) => {
            // The line's own update, read after the reply.
            s.chat.bookings.push(JSON.stringify({ latest_line: 'adds an extra', check_in: null, nights: null, guests: null, room: null, add_ons: ['champagne'] }))
        }, noDate)
        const answer = chat.requests.filter((r) => !r.response_format).at(-1)!.messages.at(-1)!
        expect(answer).toMatchObject({ role: 'tool', tool_call_id: 'c' })
        expect(JSON.parse(answer.content!)).toEqual({ status: 'refused', error: 'Nothing was charged: the charge needs check_in, a date that is not in the past (YYYY-MM-DD).' })
        expect(answer.content).not.toContain('$')
        expect(session['charged']).toBeNull()
        for (let i = 0; i < 4; i++) voice.play(2 + i)
        expect(session.current.booking).toMatchObject({ roomId: 'presidential', payment: 'none' })
        expect(cues.map((c) => c.cue)).not.toContain('declined')
        // The line is read for the card as any other, and its update lands.
        expect(chat.requests.filter((r) => r.response_format)).toHaveLength(2)
        await tick()
        await tick()
        expect(session.current.booking.addOnIds).toEqual(['limousine', 'champagne'])
    })

    it('isn\'t changed by the line that had it charged, which is not read for the card', async () => {
        const { chat, session } = await bookIt()
        await tick()
        await tick()
        // Only the first line was read for the card.
        expect(chat.requests.filter((r) => r.response_format).length).toBe(1)
        expect(session.current.booking).toMatchObject({ addOnIds: STAY.add_ons })
    })

    it('reads the line for the card once, if she is cut off before a word while still writing', async () => {
        const { chat, session } = await bookIt(undefined, STAY, true)
        session.tap()
        for (let i = 0; i < 4; i++) await tick()
        expect(session.current.booking.payment).toBe('none')
        expect(chat.requests.filter((r) => r.response_format)).toHaveLength(2)
    })

    it('reads the line for the card after she is cut off before a word, even if an earlier update is still out', async () => {
        let release = () => {}
        const { chat, session } = await bookIt(({ chat }) => {
            chat.held = new Promise<void>((resolve) => (release = resolve))
        })
        session.tap()
        chat.held = null
        release()
        for (let i = 0; i < 4; i++) await tick()
        expect(chat.requests.filter((r) => r.response_format)).toHaveLength(2)
        // Back to the card before the charge, then the first line's update.
        expect(session.current.booking).toMatchObject({ roomId: 'presidential', addOnIds: ['limousine'], payment: 'none' })
    })

    it('keeps the first charge if she charges again once declined and is cut off before a word', async () => {
        const { ear, chat, voice, session } = await bookIt()
        for (let i = 0; i < 4; i++) voice.play(2 + i)
        voice.handlers!.onFinished()
        expect(session.current.booking.payment).toBe('declined')
        session.tap()
        await tick()
        chat.bookings.push(JSON.stringify({ latest_line: 'other', check_in: null, nights: null, guests: null, room: null, add_ons: [] }))
        ear.hear('Try it again.')
        await tick()
        await tick()
        chat.open.push({ kind: 'tool_calls', calls: [{ id: 'd', type: 'function', function: { name: 'charge_card_on_file', arguments: JSON.stringify({ room: 'garden', nights: 1, add_ons: [] }) } }] })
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
        const call = (id: string, room: string) => ({ id, type: 'function' as const, function: { name: 'charge_card_on_file', arguments: JSON.stringify({ ...STAY, room, add_ons: [] }) } })
        s.chat.open.push({ kind: 'tool_calls', calls: [call('a', 'garden'), call('b', 'presidential')] })
        s.chat.open.close()
        await tick()
        await tick()
        const answers = s.chat.requests.filter((r) => !r.response_format).at(-1)!.messages.filter((m) => m.role === 'tool')
        expect(answers.map((m) => m.content)).toEqual(['{"status":"declined","total":"$420"}', '{"status":"declined","total":"$420"}'])
        expect(s.session.current.booking).toMatchObject({ roomId: 'garden', addOnIds: [] })
    })

    it('starts over from an empty card, with nothing charged, while she says it', async () => {
        const { chat, voice, session } = await bookIt()
        voice.play(2)
        session.reset()
        expect(session.current.booking).toMatchObject({ roomId: null, addOnIds: [], payment: 'none' })
        expect(session['charged']).toBeNull()
        // The old reply's end changes nothing.
        voice.play(3)
        voice.play(4)
        expect(session.current.booking.payment).toBe('none')
        expect(chat.requests.filter((r) => r.response_format)).toHaveLength(1)
    })

    it('ends the call, with no reply, when the guest then says goodbye', async () => {
        const { ear, chat, voice, cues, session } = await bookIt()
        for (let i = 0; i < 4; i++) voice.play(5 + i)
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
        for (let i = 0; i < 4; i++) voice.play(5 + i)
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
        expect(session.current.booking).toMatchObject({ roomId: 'presidential', payment: 'declined' })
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
