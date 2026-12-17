/// <reference types="vitest/config" />
import { appendFileSync } from 'node:fs'
import type { IncomingMessage, ServerResponse } from 'node:http'
import react from '@vitejs/plugin-react'
import { defineConfig, loadEnv } from 'vite'
import type { Plugin } from 'vite'
import { cueLine } from './src/cues.ts'

/**
 * Dev only, and off unless VITE_CUES=1: POST /__cue appends the cue's JSON, one line each, to the file CUES_FILE names.
 * A recording uses the cues to time its cut-in and to line its sound up with the picture (see the README).
 */
function cues(file: string | undefined): Plugin {
    return {
        name: 'harbour-light-cues',
        apply: 'serve',
        configureServer(server) {
            server.middlewares.use('/__cue', (request: IncomingMessage, response: ServerResponse) => {
                if (request.method !== 'POST' || !file) {
                    response.statusCode = file ? 405 : 404
                    response.end()
                    return
                }
                let body = ''
                request.setEncoding('utf8')
                request.on('data', (chunk: string) => {
                    body += chunk
                    if (body.length > 64 * 1024) request.destroy()
                })
                request.on('end', () => {
                    try {
                        appendFileSync(file, cueLine(body))
                        response.statusCode = 204
                    } catch {
                        response.statusCode = 400
                    }
                    response.end()
                })
            })
        },
    }
}

export default defineConfig(({ mode }) => {
    const env = loadEnv(mode, process.cwd(), '')
    const on = env.VITE_CUES === '1'
    return {
        plugins: [react(), ...(on ? [cues(env.CUES_FILE)] : [])],
        server: { host: 'localhost', port: 5173, strictPort: true },
        test: { environment: 'node', include: ['test/**/*.test.ts'] },
    }
})
