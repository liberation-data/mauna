// A client for the Fornax4j server's OpenAI-compatible chat API: streamed replies with tool calls, and replies held
// to a JSON schema.

export interface ToolCall {
    readonly id: string
    readonly type: 'function'
    readonly function: { readonly name: string; readonly arguments: string }
}

export type ChatMessage =
    | { readonly role: 'system' | 'user'; readonly content: string }
    | { readonly role: 'assistant'; readonly content: string | null; readonly tool_calls?: readonly ToolCall[] }
    | { readonly role: 'tool'; readonly tool_call_id: string; readonly content: string }

export interface ChatRequest {
    readonly messages: readonly ChatMessage[]
    readonly tools?: readonly unknown[]
    readonly tool_choice?: 'auto' | 'none' | 'required'
    readonly response_format?: unknown
    readonly max_tokens?: number
    readonly temperature?: number
}

/**
 * One streamed piece of a reply: text to show and speak; a tool call begun, as soon as its name is written whole,
 * before the rest of its arguments; or the finished tool calls.
 */
export type ChatEvent =
    | { readonly kind: 'text'; readonly text: string }
    | { readonly kind: 'tool_call_started'; readonly name: string }
    | { readonly kind: 'tool_calls'; readonly calls: readonly ToolCall[] }

export interface ChatClient {
    /** The model's id, as the server names it. */
    readonly model: string
    stream(request: ChatRequest, signal?: AbortSignal): AsyncIterable<ChatEvent>
    complete(request: ChatRequest, signal?: AbortSignal): Promise<string>
}

export function fornaxChat(baseUrl: string, model: string, fetchImpl: typeof fetch = fetch): ChatClient {
    const url = `${baseUrl.replace(/\/$/, '')}/v1/chat/completions`
    const post = (body: object, signal?: AbortSignal) =>
        fetchImpl(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ model, ...body }), signal })
    return {
        model,
        async *stream(request, signal) {
            const response = await post({ ...request, stream: true }, signal)
            if (!response.ok || !response.body) throw new Error(`chat: ${response.status} ${await response.text()}`)
            yield* chatEvents(sseData(response.body))
        },
        async complete(request, signal) {
            const response = await post({ ...request, stream: false }, signal)
            if (!response.ok) throw new Error(`chat: ${response.status} ${await response.text()}`)
            const json = await response.json()
            return json.choices?.[0]?.message?.content ?? ''
        },
    }
}

/** The `data:` payloads of a server-sent event stream, up to `[DONE]`. */
export async function* sseData(body: ReadableStream<Uint8Array>): AsyncIterable<string> {
    const reader = body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    try {
        for (;;) {
            const { value, done } = await reader.read()
            if (done) break
            buffer += decoder.decode(value, { stream: true })
            let cut: number
            while ((cut = buffer.search(/\r?\n\r?\n/)) >= 0) {
                const event = buffer.slice(0, cut)
                buffer = buffer.slice(cut).replace(/^\r?\n\r?\n/, '')
                const data = event.split(/\r?\n/).filter((l) => l.startsWith('data:')).map((l) => l.slice(5).trimStart()).join('\n')
                if (data === '[DONE]') return
                if (data) yield data
            }
        }
    } finally {
        reader.releaseLock()
    }
}

/**
 * Streamed chunks as events: each text delta at once, each tool call's start once its name is whole (its arguments
 * come on without more of it, or another call begins), and the tool calls assembled from their pieces at the end.
 */
export async function* chatEvents(data: AsyncIterable<string>): AsyncIterable<ChatEvent> {
    const calls: { id: string; name: string; arguments: string; started: boolean }[] = []
    // A name may come in pieces: its start is told once the name is whole, so the name told is the tool's.
    const start = function* (call: (typeof calls)[number] | undefined): Iterable<ChatEvent> {
        if (!call || call.started || !call.name) return
        call.started = true
        yield { kind: 'tool_call_started', name: call.name }
    }
    for await (const payload of data) {
        const chunk = JSON.parse(payload)
        if (chunk.error) throw new Error(`chat: ${chunk.error.message ?? JSON.stringify(chunk.error)}`)
        const delta = chunk.choices?.[0]?.delta ?? {}
        if (typeof delta.content === 'string' && delta.content) yield { kind: 'text', text: delta.content }
        for (const piece of delta.tool_calls ?? []) {
            const at = piece.index ?? calls.length
            if (!calls[at]) yield* start(calls.at(-1))
            const call = (calls[at] ??= { id: '', name: '', arguments: '', started: false })
            if (piece.id) call.id = piece.id
            if (piece.function?.name) call.name += piece.function.name
            else if (piece.function?.arguments) yield* start(call)
            if (piece.function?.arguments) call.arguments += piece.function.arguments
        }
    }
    for (const call of calls) yield* start(call)
    if (calls.length) {
        yield {
            kind: 'tool_calls',
            calls: calls.map((c, i) => ({ id: c.id || `call_${i}`, type: 'function', function: { name: c.name, arguments: jsonOrEmpty(c.arguments) } })),
        }
    }
}

/**
 * Tool-call arguments as JSON, or `{}` if a small model wrote something else: the call goes back to the server in
 * the history, which refuses arguments it can't parse.
 */
export function jsonOrEmpty(args: string): string {
    try {
        JSON.parse(args)
        return args
    } catch {
        return '{}'
    }
}
