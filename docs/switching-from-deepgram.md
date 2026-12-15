# Moving a client from Deepgram to Mauna

A client written for Deepgram's API moves to Mauna by changing its base URL. This note covers what else has to line
up, using the shape of a common client: a desktop app whose own backend hands the app a long-lived key, which the app
then uses to open Deepgram's listen and speak sockets directly.

## Who issues the key

On Deepgram, the backend holds an account key and makes each user a key. On Mauna it is the same, through the
same Manage API:

1. The backend holds Mauna's master key (`MAUNA_API_KEY`) or a per-user key with the `admin` scope. Make that admin
   key once with `mauna keys create --scope admin --comment backend`.
2. It finds Mauna's one project: `GET /v1/projects`, which returns `projects[0].project_id`.
3. It makes the user a key with only the voice scopes:

   ```http
   POST /v1/projects/{project_id}/keys
   Authorization: Token <admin key>
   Content-Type: application/json

   {"comment": "user 42", "scopes": ["listen", "speak"]}
   ```

   The answer's `key` is the secret, shown this once; `api_key_id` names it from then on. Deepgram's `member` scope
   works too. To make a key expire, add `time_to_live_in_seconds` or `expiration_date`.
4. It hands that key to the app, which opens `/v1/listen` and `/v1/speak` exactly as before: with the `token`
   subprotocol (`['token', key]`) in a browser, or `Authorization: Token <key>` elsewhere.
5. To cut a user off: `DELETE /v1/projects/{project_id}/keys/{api_key_id}`. Within a second the key is refused,
   along with any token it minted, and every socket it opened is closed.

So the client's contract doesn't change: it still receives a key and a base URL from its backend. Only the backend
changes what it calls to make the key. Short-lived tokens (`/v1/auth/grant`) are there for clients that want them;
this one doesn't need them.

## Mauna's settings

- **Allowed origins.** A browser sends an `Origin`. Mauna refuses any origin it isn't told to allow, so set
  `MAUNA_ALLOWED_ORIGINS` to the app's own (for a local backend, say `http://127.0.0.1:<port>`).
- **Address.** Mauna listens on loopback unless `MAUNA_HOST` says otherwise, and it needs `MAUNA_API_KEY` to bind
  anywhere else. Give the backend `http://127.0.0.1:54155` (or the configured `MAUNA_PORT`) as the base URL.
- **Models.** A transcription client may keep naming Deepgram's models (`nova-3`): those map to
  `MAUNA_LISTEN_MODEL`. A speaking client sets `model` to a local voice (`kokoro-af_heart`), from `GET /v1/models`, or
  leaves it out for `MAUNA_SPEAK_MODEL` and `MAUNA_SPEAK_VOICE`. Deepgram's voice names (`aura-2-thalia-en`) are
  refused with a 400 that names the voices on offer.
- **One Mauna per data folder** (`MAUNA_DATA_DIR`), which holds the keys and usage.

## What a typical client sends, and how Mauna takes it

The replay test (`ClientReplayTest`) drives Mauna exactly as such a client does: its key check, its voice list, a
listen socket with `endpointing`, `interim_results`, `utterance_end_ms`, `punctuate`, `smart_format` and `replace`,
KeepAlive every 8 s, and a close without waiting for `Metadata`. It then sends sentence-by-sentence Speak, Flush,
Flushed, Close on the speak socket, with barge-in. Every field the client reads is there.

Known differences:
- **Live transcription** runs on Fornax4j's live transcription, for a model whose engine transcribes live. For one
  that doesn't, the listen socket closes with 1011, and a client that reconnects on errors gives up.
- **`endpointing`** is held to 100 to 10000 ms, Fornax4j's bounds: Deepgram's default of 10 ms waits 100 ms of silence.
- **No `language`.** Deepgram assumes English for its model names; Mauna lets the model detect the language (#69).
  Until that's fixed, send `language=en`.
- **The voice list** has no `metadata.display_name` or `accent` yet (#70), so a picker that builds names from them
  shows the model's name for every voice.
- **`smart_format`** punctuates and paragraphs; Deepgram's number, date and currency formatting isn't done.
- **Pre-recorded audio** in MP3, FLAC, Ogg or WebM is decoded on Linux (kernel 6.7 or later). On macOS or Windows, or over a remote
  Fornax4j server, it is a 415: send WAV or raw `linear16` there. MP4/M4A and AAC are a 415 everywhere.
