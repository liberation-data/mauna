// What the guest said in one turn, from the listen socket's messages: the finals so far, the partial after them, and
// whether the turn is over. Deepgram's rules: a Results with is_final is settled text; with speech_final too, the
// speaker paused (endpointing); from_finalize answers a Finalize; UtteranceEnd says a longer silence followed.

export type Verdict = 'partial' | 'ended' | 'none'

interface Results {
    readonly type: 'Results'
    readonly is_final?: boolean
    readonly speech_final?: boolean
    readonly from_finalize?: boolean
    readonly start?: number
    readonly duration?: number
    readonly channel?: { readonly alternatives?: readonly { readonly transcript?: string; readonly words?: readonly { readonly end?: number }[] }[] }
}

export class TurnText {
    private readonly finals: string[] = []
    private partial = ''
    private end = 0
    private finalizing = false

    /** Takes a message from the socket; says whether it changed the partial text or ended the turn. */
    add(message: unknown): Verdict {
        const type = (message as { type?: string } | null)?.type
        if (type === 'UtteranceEnd') return this.finals.length > 0 ? 'ended' : 'none'
        if (type !== 'Results') return 'none'
        const results = message as Results
        const alternative = results.channel?.alternatives?.[0]
        const transcript = (alternative?.transcript ?? '').trim()
        if (!results.is_final) {
            if (transcript === this.partial) return 'none'
            this.partial = transcript
            return 'partial'
        }
        this.partial = ''
        if (transcript) {
            this.finals.push(transcript)
            const words = alternative?.words ?? []
            const lastWord = words.at(-1)?.end
            this.end = typeof lastWord === 'number' ? lastWord : (results.start ?? 0) + (results.duration ?? 0)
        }
        if (results.from_finalize && this.finalizing) return 'ended'
        if (results.speech_final && this.finals.length > 0) return 'ended'
        return transcript ? 'partial' : 'none'
    }

    /** A Finalize was sent: the final answering it ends the turn. */
    finishing(): void {
        this.finalizing = true
    }

    /** The settled text. */
    final(): string {
        return this.finals.join(' ')
    }

    /** The settled text and the partial after it, as shown while listening. */
    sofar(): string {
        return [...this.finals, this.partial].filter(Boolean).join(' ')
    }

    /** Where the last settled word ends, in seconds of the audio sent. */
    endsAt(): number {
        return this.end
    }
}
