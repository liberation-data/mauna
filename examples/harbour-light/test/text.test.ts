import { describe, expect, it } from 'vitest'
import { chatEvents, jsonOrEmpty, sseData } from '../src/chat.ts'
import { Conversation, transcript } from '../src/conversation.ts'
import { Segmenter, speakable } from '../src/segments.ts'
import { TurnText } from '../src/turn-text.ts'

describe('cutting a reply into pieces', () => {
    const all = (chunks: string[]) => {
        const s = new Segmenter()
        const out = chunks.flatMap((c) => s.push(c))
        const rest = s.flush()
        return rest ? [...out, rest] : out
    }

    it('gives each sentence as soon as the next has begun', () => {
        const s = new Segmenter()
        expect(s.push('Lovely. We have')).toEqual(['Lovely.'])
        expect(s.push(' the Garden Room at $210 a night')).toEqual([])
        expect(s.push('! Or')).toEqual(['We have the Garden Room at $210 a night!'])
        expect(s.flush()).toBe('Or')
    })

    it('keeps prices, decimals and abbreviations whole', () => {
        expect(all(['It is $4,800 a night. ', 'Mr. Smith has 2.5 bars. Fine.'])).toEqual([
            'It is $4,800 a night.',
            'Mr. Smith has 2.5 bars.',
            'Fine.',
        ])
    })

    it('cuts at a spaced dash, where a speaker pauses', () => {
        expect(all(['The Harbour View — or, if you’re feeling fancy, the suite.'])).toEqual(['The Harbour View —', 'or, if you’re feeling fancy, the suite.'])
    })

    it('ends a piece after closing quotes and ellipses', () => {
        expect(all(['She said "yes." Then… nothing.'])).toEqual(['She said "yes."', 'Then…', 'nothing.'])
    })

    it('gives nothing for nothing', () => {
        expect(all(['  '])).toEqual([])
    })

    it('reads markdown and emoji as plain words', () => {
        expect(speakable('**Lovely!** 🎉 We have\n- the `Garden Room`')).toBe('Lovely! We have the Garden Room')
        expect(speakable('## Rooms')).toBe('Rooms')
    })
})

describe('the chat stream', () => {
    const body = (text: string) =>
        new ReadableStream<Uint8Array>({
            start(controller) {
                // Split mid-event, as a network would.
                const bytes = new TextEncoder().encode(text)
                controller.enqueue(bytes.slice(0, 17))
                controller.enqueue(bytes.slice(17))
                controller.close()
            },
        })
    const collect = async <T>(it: AsyncIterable<T>) => {
        const out: T[] = []
        for await (const x of it) out.push(x)
        return out
    }

    it('gives each data payload, to [DONE]', async () => {
        const data = await collect(sseData(body('data: {"a":1}\n\n: comment\n\ndata: {"b":2}\r\n\r\ndata: [DONE]\n\ndata: {"c":3}\n\n')))
        expect(data).toEqual(['{"a":1}', '{"b":2}'])
    })

    it('gives text as it comes, a tool call\'s start once its name comes, and the calls assembled at the end', async () => {
        const chunks = [
            { choices: [{ delta: { content: 'Let me ' } }] },
            { choices: [{ delta: { content: 'look.' } }] },
            { choices: [{ delta: { tool_calls: [{ index: 0, id: 'c1', function: { name: 'look_up_', arguments: '{' } }] } }] },
            { choices: [{ delta: { tool_calls: [{ index: 0, function: { name: 'catalogue', arguments: '}' } }] } }] },
        ]
        async function* data() {
            for (const c of chunks) yield JSON.stringify(c)
        }
        expect(await collect(chatEvents(data()))).toEqual([
            { kind: 'text', text: 'Let me ' },
            { kind: 'text', text: 'look.' },
            { kind: 'tool_call_started', name: 'look_up_catalogue' },
            { kind: 'tool_calls', calls: [{ id: 'c1', type: 'function', function: { name: 'look_up_catalogue', arguments: '{}' } }] },
        ])
    })

    it("gives a tool call's start once its name is whole, as its arguments come or the next call begins", async () => {
        const chunks = [
            { choices: [{ delta: { tool_calls: [{ index: 0, id: 'p', function: { name: 'price_', arguments: '' } }] } }] },
            { choices: [{ delta: { tool_calls: [{ index: 0, function: { name: 'stay' } }] } }] },
            { choices: [{ delta: { tool_calls: [{ index: 0, function: { arguments: '{' } }] } }] },
            { choices: [{ delta: { tool_calls: [{ index: 0, function: { arguments: '}' } }] } }] },
            { choices: [{ delta: { tool_calls: [{ index: 1, id: 'q', function: { name: 'look_up_catalogue' } }] } }] },
            { choices: [{ delta: { tool_calls: [{ index: 2, id: 'r', function: { name: 'charge_card_on_file', arguments: '{}' } }] } }] },
        ]
        async function* data() {
            for (const c of chunks) yield JSON.stringify(c)
        }
        const events = await collect(chatEvents(data()))
        expect(events.slice(0, -1)).toEqual([
            { kind: 'tool_call_started', name: 'price_stay' },
            { kind: 'tool_call_started', name: 'look_up_catalogue' },
            { kind: 'tool_call_started', name: 'charge_card_on_file' },
        ])
        expect(events.at(-1)).toMatchObject({ kind: 'tool_calls', calls: [{ id: 'p' }, { id: 'q' }, { id: 'r' }] })
    })

    it('throws an error the stream reports', async () => {
        async function* data() {
            yield JSON.stringify({ error: { message: 'model not loaded' } })
        }
        await expect(collect(chatEvents(data()))).rejects.toThrow('model not loaded')
    })

    it('sends back arguments a server can parse', () => {
        expect(jsonOrEmpty('{')).toBe('{}')
        expect(jsonOrEmpty('')).toBe('{}')
        expect(jsonOrEmpty('{"a":1}')).toBe('{"a":1}')
    })
})

describe('the conversation', () => {
    const reply = (pieces: string[]) => ({
        toolMessages: [
            { role: 'assistant' as const, content: null, tool_calls: [{ id: 't', type: 'function' as const, function: { name: 'look_up_catalogue', arguments: '{}' } }] },
            { role: 'tool' as const, tool_call_id: 't', content: '{}' },
        ],
        pieces,
    })

    it('keeps a reply heard to the end whole', () => {
        const c = new Conversation('prompt')
        c.guest('Hi')
        expect(c.hasLookedUp()).toBe(false)
        c.desk(reply(['Hello.', 'How can I help?']), null)
        expect(c.hasLookedUp()).toBe(true)
        expect(c.messages().map((m) => m.role)).toEqual(['system', 'user', 'assistant', 'tool', 'assistant'])
        expect(c.messages().at(-1)).toEqual({ role: 'assistant', content: 'Hello. How can I help?' })
        expect(c.turns()).toEqual([
            { who: 'guest', text: 'Hi' },
            { who: 'desk', text: 'Hello. How can I help?', cutOff: false },
        ])
    })

    it('keeps a cut-off reply as far as it was heard, and tells the model what the guest cut in on', () => {
        const c = new Conversation('prompt')
        c.guest('A nice room, please.')
        c.desk(reply(['Lovely.', 'The Harbour View Room is $280 a night.', 'Or the Presidential Suite at $4,800 a night.', 'Unheard.']), [
            'Lovely.',
            'The Harbour View Room is $280 a night.',
            'Or the Presidential Suite at $4,800 a night.',
        ])
        c.guest('I’ll take it!')
        const messages = c.messages()
        expect(messages.at(-2)).toEqual({ role: 'assistant', content: 'Lovely. The Harbour View Room is $280 a night. Or the Presidential Suite at $4,800 a night. …' })
        expect(messages.at(-1)).toEqual({ role: 'user', content: '(cutting in as you say "Or the Presidential Suite at $4,800 a night.") I’ll take it!' })
        expect(transcript(c.turns())).toBe(
            [
                'Guest: A nice room, please.',
                'Receptionist: Lovely. The Harbour View Room is $280 a night. Or the Presidential Suite at $4,800 a night. [the guest cut in here]',
                'Guest (cutting in as she says "Or the Presidential Suite at $4,800 a night."): I’ll take it!',
            ].join('\n'),
        )
    })

    it('tells the model of a cut-in only once', () => {
        const c = new Conversation('prompt')
        c.guest('Hi')
        c.desk(reply(['One.', 'Two.']), ['One.'])
        c.guest('Wait')
        c.desk(reply(['Yes?']), null)
        c.guest('Thanks')
        expect(c.messages().at(-1)).toEqual({ role: 'user', content: 'Thanks' })
    })

    it('forgets a reply cut off before a word was heard, its lookup included', () => {
        const c = new Conversation('prompt')
        c.guest('Hi')
        c.desk(reply(['Hello.']), [])
        expect(c.messages().map((m) => m.role)).toEqual(['system', 'user'])
        expect(c.hasLookedUp()).toBe(false)
        c.guest('Hello?')
        expect(c.messages().at(-1)).toEqual({ role: 'user', content: 'Hello?' })
    })
})

describe('a turn of listening', () => {
    const results = (transcript: string, more: Record<string, unknown> = {}) => ({
        type: 'Results',
        start: 0,
        duration: 1,
        channel: { alternatives: [{ transcript, words: [] }] },
        ...more,
    })

    it('shows partials, settles finals, and ends at speech_final', () => {
        const t = new TurnText()
        expect(t.add({ type: 'SpeechStarted' })).toBe('none')
        expect(t.add(results('Hi I'))).toBe('partial')
        expect(t.add(results('Hi I'))).toBe('none')
        expect(t.sofar()).toBe('Hi I')
        expect(t.add(results('Hi! I’d like a room.', { is_final: true, channel: { alternatives: [{ transcript: 'Hi! I’d like a room.', words: [{ end: 1.4 }] }] } }))).toBe('partial')
        expect(t.add(results('Two', {}))).toBe('partial')
        expect(t.sofar()).toBe('Hi! I’d like a room. Two')
        expect(t.add(results('Two nights.', { is_final: true, speech_final: true, start: 1.5, duration: 1.2 }))).toBe('ended')
        expect(t.final()).toBe('Hi! I’d like a room. Two nights.')
        expect(t.endsAt()).toBeCloseTo(2.7)
    })

    it('waits for words before a pause ends the turn', () => {
        const t = new TurnText()
        expect(t.add(results('', { is_final: true, speech_final: true }))).toBe('none')
        expect(t.add({ type: 'UtteranceEnd' })).toBe('none')
        expect(t.add(results('Yes.', { is_final: true }))).toBe('partial')
        expect(t.add({ type: 'UtteranceEnd' })).toBe('ended')
    })

    it('ends at the final that answers a Finalize', () => {
        const t = new TurnText()
        t.add(results('Book'))
        t.finishing()
        expect(t.add(results('Book it.', { is_final: true, from_finalize: true }))).toBe('ended')
        expect(t.final()).toBe('Book it.')
    })

    it('goes on listening after a final from a Finalize it didn’t send', () => {
        const t = new TurnText()
        expect(t.add(results('Book', { is_final: true, from_finalize: true }))).toBe('partial')
        expect(t.add(results('', { is_final: true, from_finalize: true }))).toBe('none')
    })
})
