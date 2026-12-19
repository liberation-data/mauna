// Where a reply's time goes, for the end-to-end run: each chat request timed (sent, its first text or tool call, done),
// and each reply's requests laid out from the moment the guest stopped speaking to her first audio.

import type { ChatClient } from '../src/chat.ts'
import { now } from '../src/cues.ts'
import type { Cue } from '../src/cues.ts'

/** One chat request: a streamed reply round, or a whole answer (the booking card's read). Times are wall-clock ms. */
export interface ChatSpan {
    readonly kind: 'stream' | 'complete'
    readonly sent: number
    /** The first text, for a stream. */
    firstText?: number
    /** When the round's first tool call began, its name written. */
    toolStarted?: number
    /** When the round's tool calls arrived, and which. */
    toolCalls?: number
    tools?: string[]
    done?: number
}

/** `chat`, recording each request it makes in `spans`. */
export function timedChat(chat: ChatClient, spans: ChatSpan[], clock: () => number = now): ChatClient {
    return {
        model: chat.model,
        async *stream(request, signal) {
            const span: ChatSpan = { kind: 'stream', sent: clock() }
            spans.push(span)
            try {
                for await (const event of chat.stream(request, signal)) {
                    if (event.kind === 'text') span.firstText ??= clock()
                    else if (event.kind === 'tool_call_started') span.toolStarted ??= clock()
                    else {
                        span.toolCalls = clock()
                        span.tools = event.calls.map((c) => c.function.name)
                    }
                    yield event
                }
            } finally {
                span.done = clock()
            }
        },
        async complete(request, signal) {
            const span: ChatSpan = { kind: 'complete', sent: clock() }
            spans.push(span)
            try {
                return await chat.complete(request, signal)
            } finally {
                span.done = clock()
            }
        },
    }
}

/**
 * Each reply's time from the guest's speech ending (a `listening-stopped` cue's `speechEndedAt`) to her first audio
 * (the next `speech-started`), as lines: when the line was heard, then each chat request running in that time, with
 * its times from the speech's end. A booking read still running when the reply's first round is sent shares the chat
 * server with it.
 */
export function replyTimelines(cues: readonly Cue[], spans: readonly ChatSpan[]): string[] {
    // Signed: a booking read may have been sent before the guest stopped.
    const ms = (t: number | undefined, from: number) => {
        if (t === undefined) return '-'
        const d = Math.round(t - from)
        return d < 0 ? `${d}` : `+${d}`
    }
    const lines: string[] = []
    let reply = 0
    for (const stopped of cues.filter((c) => c.cue === 'listening-stopped' && typeof c.speechEndedAt === 'number')) {
        const from = stopped.speechEndedAt as number
        const started = cues.find((c) => c.cue === 'speech-started' && c.t > stopped.t)
        // A line with no reply of its own (the goodbye), or one cut in on before her audio, has nothing to lay out.
        const next = cues.find((c) => c.cue === 'listening-stopped' && c.t > stopped.t)
        if (!started || (next && next.t < started.t)) continue
        reply++
        lines.push(`reply ${reply}: heard ${ms(stopped.t, from)} ms, first audio ${ms(started.t, from)} ms`)
        for (const s of spans.filter((s) => (s.done ?? Infinity) > from && s.sent < started.t)) {
            const what = s.kind === 'complete' ? 'booking read' : s.tools ? `round, calls ${s.tools.join(', ')}` : 'round, text'
            const parts = [`sent ${ms(s.sent, from)}`]
            if (s.firstText !== undefined) parts.push(`first text ${ms(s.firstText, from)}`)
            if (s.toolStarted !== undefined) parts.push(`tool call begun ${ms(s.toolStarted, from)}`)
            if (s.toolCalls !== undefined) parts.push(`tool call ${ms(s.toolCalls, from)}`)
            parts.push(`done ${ms(s.done, from)}`)
            lines.push(`  ${what}: ${parts.join(', ')}`)
        }
    }
    return lines
}
