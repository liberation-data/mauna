// Timing cues for a recording: when the app starts and stops listening, when the desk starts and stops speaking,
// and when the piece naming the Presidential Suite starts playing. Off unless the dev server runs with VITE_CUES=1;
// then each goes to its /__cue endpoint, which appends it to a file (see vite.config.ts).

export type CueName =
    | 'listening-started'
    | 'listening-stopped'
    | 'speech-started'
    | 'speech-ended'
    | 'piece-started'
    | 'presidential'
    | 'booking'
    | 'confirmed'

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
