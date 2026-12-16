// Cuts a streamed reply into the pieces sent to be spoken, so the first sentence is spoken while the rest is
// still being written. A piece ends at a sentence's end (. ! ? or …, then a space) or at a spaced dash, where a
// speaker pauses anyway. The app tracks which pieces were heard, so the cut also decides what an interruption keeps.

const ABBREVIATIONS = new Set(['mr', 'mrs', 'ms', 'dr', 'st', 'no', 'approx', 'etc', 'e.g', 'i.e'])

export class Segmenter {
    private pending = ''

    /** Adds streamed text and gives each piece it completed, trimmed, in order. */
    push(text: string): string[] {
        this.pending += text
        const out: string[] = []
        for (;;) {
            const end = findEnd(this.pending)
            if (end < 0) break
            const piece = this.pending.slice(0, end).trim()
            this.pending = this.pending.slice(end)
            if (piece) out.push(piece)
        }
        return out
    }

    /** The rest, once the reply is complete, or null if nothing is left. */
    flush(): string | null {
        const rest = this.pending.trim()
        this.pending = ''
        return rest || null
    }
}

/** Where the first complete piece in the text ends (just past its punctuation), or -1. */
function findEnd(text: string): number {
    const re = /([.!?…]+["')\]]*|\s[—–]|\s-{2})(?=\s)/g
    for (let m = re.exec(text); m; m = re.exec(text)) {
        const end = m.index + m[0].length
        if (m[0].startsWith('.') && isAbbreviation(text.slice(0, m.index))) continue
        return end
    }
    return -1
}

function isAbbreviation(before: string): boolean {
    const word = /([A-Za-z.]+)$/.exec(before)?.[1]?.toLowerCase()
    return !!word && (ABBREVIATIONS.has(word) || /^[a-z]$/.test(word))
}

/**
 * The text as it should be read aloud: markdown marks and emoji dropped, which a small model sometimes adds even
 * when told not to. The words are left alone: the voice reads "$4,800" as money.
 */
export function speakable(text: string): string {
    return text
        .replace(/\*\*?|__|`|#+\s/g, '')
        .replace(/^\s*[-•]\s+/gm, '')
        .replace(/\p{Extended_Pictographic}️?/gu, '')
        .replace(/\s+/g, ' ')
        .trim()
}
