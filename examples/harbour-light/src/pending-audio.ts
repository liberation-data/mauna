// The microphone's audio, kept while the listen socket opens. Bounded: past its size the oldest chunks are dropped, so
// a socket slow to open can't take memory without end. The newest chunk is always kept.

export class PendingAudio {
    private chunks: { data: ArrayBuffer; at: number }[] = []
    private bytes = 0
    private readonly maxBytes: number

    /** @param maxBytes the most audio kept, in bytes */
    constructor(maxBytes: number) {
        this.maxBytes = maxBytes
    }

    /**
     * Keeps a chunk heard at wall-clock time `at` (its first sample), dropping the oldest past the limit. Answers when
     * the audio kept now starts: the stream's time zero, once it is sent.
     */
    push(data: ArrayBuffer, at: number): number {
        this.chunks.push({ data, at })
        this.bytes += data.byteLength
        while (this.bytes > this.maxBytes && this.chunks.length > 1) this.bytes -= this.chunks.shift()!.data.byteLength
        return this.chunks[0].at
    }

    /** The chunks kept, oldest first; it's empty after. */
    drain(): ArrayBuffer[] {
        const chunks = this.chunks.map((c) => c.data)
        this.chunks = []
        this.bytes = 0
        return chunks
    }
}
