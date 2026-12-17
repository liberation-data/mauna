// Timing cues for a recording: when the app starts and stops listening, when the desk starts and stops speaking,
// when the piece quoting the Presidential Suite's price starts playing, and the one asking for another card; when
// the card shows Declined, and when the call ends. Off unless the dev server runs with VITE_CUES=1;
// then each goes to its /__cue endpoint, which appends it to a file (see vite.config.ts).

export type CueName =
    | 'listening-started'
    | 'listening-stopped'
    | 'speech-started'
    | 'speech-ended'
    | 'piece-started'
    | 'price'
    | 'on-file'
    | 'another'
    | 'booking'
    | 'processing-started'
    | 'processing-ended'
    | 'declined'
    | 'call-ended'

export interface Cue {
    readonly cue: CueName
    /** Wall-clock time, ms since the epoch, to the microsecond where the browser gives it. */
    readonly t: number
    readonly [detail: string]: unknown
}

export type CueSink = (cue: CueName, detail?: Record<string, unknown>) => void

export const now = (): number => performance.timeOrigin + performance.now()

export function cueSink(enabled: boolean, post: (cue: Cue) => void = postCue): CueSink {
    if (!enabled) return () => {}
    return (cue, detail = {}) => post({ cue, t: now(), ...detail })
}

function postCue(cue: Cue): void {
    void fetch('/__cue', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(cue), keepalive: true }).catch(() => {})
}

/**
 * One line for the cues file from a posted body, or an error if it isn't a cue. The dry run reads the file line by
 * line and looks at each one's `cue`, so a line of anything else (`null`, say) would break it.
 */
export function cueLine(body: string): string {
    const cue = JSON.parse(body)
    if (typeof cue !== 'object' || cue === null || Array.isArray(cue) || typeof cue.cue !== 'string') throw new Error('not a cue')
    return `${JSON.stringify(cue)}\n`
}
