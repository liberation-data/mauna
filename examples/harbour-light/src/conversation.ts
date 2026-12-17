// The conversation as the model is given it. An interrupted reply is kept as far as the guest heard it: the pieces
// that had started playing, whole, then "…". So a guest who cuts in with "I'll take it" while the Presidential
// Suite is being offered has, in the history, the suite as the last thing offered.

import type { ChatMessage } from './chat.ts'
import { guestWords } from './prompts.ts'

export interface Turn {
    readonly who: 'guest' | 'desk'
    readonly text: string
    /** For the desk: the guest cut in before she finished. */
    readonly cutOff?: boolean
    /** For the guest: the piece the desk was saying when they cut in. */
    readonly cutInOn?: string
}

export class Conversation {
    private readonly history: ChatMessage[] = []
    private readonly spoken: Turn[] = []
    private cutInOn: string | null = null

    private readonly systemPrompt: string

    constructor(systemPrompt: string) {
        this.systemPrompt = systemPrompt
    }

    /** The messages for the next request: the system prompt, then the history. */
    messages(): ChatMessage[] {
        return [{ role: 'system', content: this.systemPrompt }, ...this.history]
    }

    /** What was said, in order, as the transcript shows it. */
    turns(): readonly Turn[] {
        return this.spoken
    }

    /** Whether the catalogue has been looked up in this conversation, so its prices are in the history. */
    hasLookedUp(): boolean {
        return this.history.some((m) => m.role === 'tool')
    }

    /** The guest's words; if they cut the desk off, the model is told what she was saying. */
    guest(text: string): void {
        const cutInOn = this.cutInOn
        this.cutInOn = null
        this.history.push({ role: 'user', content: guestWords(text, cutInOn) })
        this.spoken.push(cutInOn ? { who: 'guest', text, cutInOn } : { who: 'guest', text })
    }

    /**
     * Records the desk's reply: its tool exchanges, then what she said. `heard` is null when the reply played to
     * its end, or the pieces that had started playing when the guest cut in. A reply cut off before a word was heard
     * leaves no trace, its tool exchanges included, as if it had never begun. Returns whether the reply was kept.
     */
    desk(reply: { readonly toolMessages: readonly ChatMessage[]; readonly pieces: readonly string[] }, heard: readonly string[] | null): boolean {
        const said = (heard ?? reply.pieces).join(' ').trim()
        if (!said) return false
        const cutOff = heard !== null
        const text = cutOff ? `${said} …` : said
        this.history.push(...reply.toolMessages, { role: 'assistant', content: text })
        this.spoken.push({ who: 'desk', text: said, cutOff })
        this.cutInOn = cutOff ? (heard?.at(-1) ?? null) : null
        return true
    }
}

/** The conversation as a script, for the model that keeps the booking card. */
export function transcript(turns: readonly Turn[]): string {
    return turns
        .map((t) => {
            if (t.who === 'desk') return `Receptionist: ${t.text}${t.cutOff ? ' [the guest cut in here]' : ''}`
            return t.cutInOn ? `Guest (cutting in as she says "${t.cutInOn}"): ${t.text}` : `Guest: ${t.text}`
        })
        .join('\n')
}
