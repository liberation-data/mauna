import { describe, expect, it } from 'vitest'
import { replyTimelines, timedChat } from '../scripts/chat-timing.ts'
import type { ChatSpan } from '../scripts/chat-timing.ts'
import type { ChatClient, ChatEvent } from '../src/chat.ts'
import type { Cue } from '../src/cues.ts'

/** A chat that streams `events`, each one tick of the clock apart, and answers `complete` after a tick. */
function fakeChat(events: ChatEvent[], clock: { t: number }): ChatClient {
    return {
        model: 'fake',
        async *stream() {
            for (const event of events) {
                clock.t += 10
                yield event
            }
            clock.t += 10
        },
        async complete() {
            clock.t += 100
            return '{}'
        },
    }
}

const call = { id: 'c1', type: 'function' as const, function: { name: 'price_stay', arguments: '{}' } }

describe('timing the chat', () => {
    it('times a round that calls a tool, and one that writes', async () => {
        const clock = { t: 1000 }
        const spans: ChatSpan[] = []
        const toolRound = timedChat(fakeChat([{ kind: 'tool_call_started', name: 'price_stay' }, { kind: 'tool_calls', calls: [call] }], clock), spans, () => clock.t)
        for await (const _ of toolRound.stream({ messages: [] })) void _
        const textRound = timedChat(fakeChat([{ kind: 'text', text: 'Hi' }, { kind: 'text', text: '!' }], clock), spans, () => clock.t)
        for await (const _ of textRound.stream({ messages: [] })) void _
        expect(spans).toEqual([
            { kind: 'stream', sent: 1000, toolStarted: 1010, toolCalls: 1020, tools: ['price_stay'], done: 1030 },
            { kind: 'stream', sent: 1030, firstText: 1040, done: 1060 },
        ])
    })

    it('times a whole answer, and a request that fails', async () => {
        const clock = { t: 0 }
        const spans: ChatSpan[] = []
        await timedChat(fakeChat([], clock), spans, () => clock.t).complete({ messages: [] })
        const failing: ChatClient = { model: 'x', stream: () => { throw new Error('down') }, complete: async () => { clock.t += 5; throw new Error('down') } }
        await expect(timedChat(failing, spans, () => clock.t).complete({ messages: [] })).rejects.toThrow('down')
        expect(spans).toEqual([{ kind: 'complete', sent: 0, done: 100 }, { kind: 'complete', sent: 100, done: 105 }])
    })

    it('times a round that fails part way', async () => {
        const clock = { t: 0 }
        const spans: ChatSpan[] = []
        const failing: ChatClient = {
            model: 'x',
            async *stream() {
                clock.t += 10
                yield { kind: 'text', text: 'Hi' }
                clock.t += 10
                throw new Error('down')
            },
            complete: async () => '{}',
        }
        const round = async () => {
            for await (const _ of timedChat(failing, spans, () => clock.t).stream({ messages: [] })) void _
        }
        await expect(round()).rejects.toThrow('down')
        expect(spans).toEqual([{ kind: 'stream', sent: 0, firstText: 10, done: 20 }])
    })

    it("lays out each reply's requests from the guest's speech ending to her first audio", () => {
        const cues: Cue[] = [
            { cue: 'listening-stopped', t: 1500, speechEndedAt: 1000 },
            { cue: 'speech-started', t: 4000 },
            // the goodbye: no reply of its own
            { cue: 'listening-stopped', t: 9500, speechEndedAt: 9000 },
        ]
        const spans: ChatSpan[] = [
            { kind: 'complete', sent: 200, done: 800 },             // over before she stopped: not shown
            { kind: 'complete', sent: 900, done: 1700 },            // a booking read still running
            { kind: 'stream', sent: 1510, toolStarted: 2200, toolCalls: 2600, tools: ['price_stay'], done: 2610 },
            { kind: 'stream', sent: 2620, firstText: 3500, done: 5000 },
            { kind: 'complete', sent: 5000, done: 5600 },           // after her first audio: not shown
        ]
        expect(replyTimelines(cues, spans)).toEqual([
            'reply 1: heard +500 ms, first audio +3000 ms',
            '  booking read: sent -100, done +700',
            '  round, calls price_stay: sent +510, tool call begun +1200, tool call +1600, done +1610',
            '  round, text: sent +1620, first text +2500, done +4000',
        ])
    })

    it('leaves out a line cut in on before her first audio', () => {
        const cues: Cue[] = [
            { cue: 'listening-stopped', t: 100, speechEndedAt: 50 },
            { cue: 'listening-stopped', t: 300, speechEndedAt: 250 },
            { cue: 'speech-started', t: 900 },
        ]
        expect(replyTimelines(cues, [])).toEqual(['reply 1: heard +50 ms, first audio +650 ms'])
    })
})
