# Ending a call

A voice agent needs a clean way to hang up when the caller is done ("That's all, thanks!"). Deciding to hang up is the
agent's job: its language model calls an `end_call` tool. Mauna does the mechanics. It lets the goodbye play out,
gives the caller a moment to speak up, and then ends the conversation.

These are Mauna's own messages on the `/v1/speak` socket. Deepgram's clients never send them, so nothing changes for a
client that doesn't.

## On the speak socket

| Message | Does |
|---|---|
| `{"type":"EndAfterSpeech","reason":"caller_done","grace_ms":2000}` | Ends the conversation once what is left has been spoken and has played, and a grace window has passed. |
| `{"type":"CancelEnd"}` | Takes a pending end back. |

And what Mauna sends:

| Message | Means |
|---|---|
| `{"type":"ConversationEnded","reason":"caller_done"}` | The end went ahead. The socket closes next, with 1000. |
| `{"type":"EndCancelled","cause":"client"}` | A pending end was taken back. The socket carries on as before. |

### `EndAfterSpeech`

- **What's left is spoken.** Text you sent with `Speak` but didn't flush is flushed and spoken, and answered with
  `Flushed` as any flush is. Flushes already queued are spoken first.
- **It waits for the speech to play.** Mauna counts the audio as playing at real time from when it was sent, so the
  end comes after the caller has heard the goodbye, not just after it was sent. Audio sent before a `Clear` isn't
  counted: a client that clears stops playing what it had.
- **Then the grace window.** `grace_ms` gives the caller time to say "wait, one more thing". It is 0 to 10000 ms, or
  2000 if left out.
- **Then `ConversationEnded`,** carrying the `reason` you gave, and the socket closes with 1000. `reason` is your
  own short word or two, up to 64 characters, for your logs; it is `ended` if left out.
- **A working sound** that's playing fades out, as for `Close`.

Only one end can be pending at a time. Another `EndAfterSpeech` while one is pending is answered with a `Warning`;
send `CancelEnd` first to change it.

### What takes it back

A pending end is cancelled, and Mauna sends `EndCancelled` with its `cause`, by:

| Sent | `cause` |
|---|---|
| `CancelEnd` | `client` |
| `Speak` or `Flush`: the agent has more to say | `speech` |
| `Clear` | `clear` |
| `StartWorking`: the agent went back to work | `working` |
| The caller heard on a joined listen socket ([below](#join-your-sockets-and-mauna-cancels-it)) | `caller_speech` |

The message then does what it always does. One refused with a `Warning`, such as a `Speak` whose `text` isn't a
string, takes nothing back, and nor does `StartWorking` with the sound `none`, which only stops one. Other messages,
`StopWorking` and `AddWorkingSound` among them, leave the end pending. `CancelEnd` with no end pending is answered with
a `Warning`.

`Close` while an end is pending closes the socket as you asked, with neither `ConversationEnded` nor `EndCancelled`,
and an `EndAfterSpeech` after `Close` is ignored, as any message is. If speaking the goodbye fails, the socket closes
with 1011, as for any failed speech, and no `ConversationEnded` comes.

## Join your sockets, and Mauna cancels it

**The speak socket can't hear the caller.** The caller is heard on your listen socket (`/v1/listen`) or your
Realtime session (`/v1/realtime`). Join them to your speak socket with the same `conversation=<id>` on each, under the
same key, and Mauna does the rest:

- **The caller's speech cancels a pending end.** Speech heard on the listen side, the start of speech or a transcript
  with words, cancels it, and the speak socket sends `EndCancelled` with the cause `caller_speech`. The start of speech
  counts whether or not you asked for `vad_events`, which only says whether you're sent `SpeechStarted`. A final sent
  empty, as one Whisper writes for a hum is ([Compatibility](compatibility.md)), cancels nothing; but a hum loud enough
  to start speech does, as it would in your own app.
- **The end closes the listen socket too.** When the conversation ends, the listen socket sends
  `{"type":"ConversationEnded","reason":"..."}` with the same reason and closes with 1000. It stops listening there:
  no last transcript and no closing `Metadata` follow. The Realtime socket does the same.
- **The id is your own:** 1 to 128 letters, digits, `.`, `_`, `:` or `-`, such as a random UUID. Anything else is
  refused with a 400 before the socket opens; an empty `conversation=` is taken as none, as any empty parameter is. A
  conversation is the key's: the same id under another key is another conversation, and a key and the tokens it mints
  share their conversations. Inside a Fornax4j server, each of its keys opens Mauna as the master key does
  ([Keys](fornax4j-plugin.md#keys)), so all of them, `MAUNA_API_KEY` and the tokens they mint share one set of
  conversations; on a Mauna without keys, everyone does. So if you hand a key's tokens to several callers, or a
  server's keys to several apps, make each id one they can't guess, not a call number: anyone who shares the
  conversations and knows an id can join that conversation, and end it.
- **Any number of sockets may join,** so a listen socket that reconnects can join again before the old one has gone.
  Sockets without `conversation` work exactly as before, and a socket that closes leaves its conversation.

```js
const conversation = crypto.randomUUID()
const listen = new WebSocket(`${MAUNA}/v1/listen?encoding=linear16&sample_rate=16000&conversation=${conversation}`,
  ['token', token])
const speak = new WebSocket(`${MAUNA}/v1/speak?encoding=linear16&sample_rate=24000&conversation=${conversation}`,
  ['token', token])

speak.onmessage = (e) => {
  if (typeof e.data !== 'string') return play(e.data)
  const msg = JSON.parse(e.data)
  if (msg.type === 'ConversationEnded') hangUp(msg.reason)   // the listen socket is closing too
}
```

If your app plays the agent through a speaker the caller's microphone hears, with no echo cancellation, the agent's
own goodbye may be heard as the caller and cancel the end. Phones and WebRTC cancel echo; if yours doesn't, cancel
the end yourself, as below, and only on speech you know is the caller's.

## Or cancel it yourself

Without `conversation`, when your listen side hears the caller while an end is pending, your app sends `CancelEnd`
itself.

If your app already stops a reply when the caller talks over it, it already knows when the caller speaks: send
`CancelEnd` at the same moment.

```js
let ending = false

function endCall(reason) {
  ending = true
  speak.send(JSON.stringify({ type: 'EndAfterSpeech', reason, grace_ms: 2000 }))
}

listen.onmessage = (e) => {
  const msg = JSON.parse(e.data)
  // SpeechStarted needs vad_events=true; a transcript with words works too.
  const heard = msg.type === 'SpeechStarted'
    || (msg.type === 'Results' && msg.channel.alternatives[0].transcript.trim() !== '')
  if (heard && ending) {
    ending = false
    speak.send(JSON.stringify({ type: 'CancelEnd' }))
  }
  // ... the rest of your handling
}

speak.onmessage = (e) => {
  if (typeof e.data !== 'string') return play(e.data)
  const msg = JSON.parse(e.data)
  if (msg.type === 'EndCancelled') ending = false
  if (msg.type === 'ConversationEnded') {
    ending = false
    listen.send(JSON.stringify({ type: 'CloseStream' }))   // its last transcript comes, then it closes
    hangUp(msg.reason)
  }
}
```

## Giving your agent an `end_call` tool

Offer the agent's language model a tool it calls when the conversation is over, and have your app send
`EndAfterSpeech` when it does. With an OpenAI-style tool definition:

```json
{
  "type": "function",
  "function": {
    "name": "end_call",
    "description": "Hang up. Call this only once the caller has said they're done, after you've said goodbye.",
    "parameters": {
      "type": "object",
      "properties": {
        "reason": { "type": "string", "description": "Why the call is ending, in a word or two, such as caller_done." }
      },
      "required": ["reason"]
    }
  }
}
```

- **Say goodbye first.** Have the model's goodbye spoken in the same turn, before the tool call takes effect. Send its
  text with `Speak`, then `EndAfterSpeech`: Mauna flushes the goodbye, plays it, and then ends.
- **Don't ask the model for another reply after `end_call`.** Many agent loops send a tool's result back to the model
  and speak what it answers, and some start a working sound while a tool runs. After `end_call`, a reply's `Speak` or
  a `StartWorking` takes the end back, so the call never ends: end the turn there instead.
- **Keep the grace short.** One to three seconds is enough for "wait, one more thing", and short enough that a caller
  who has said goodbye isn't left waiting on the line.
- **If the caller speaks in the grace window,** the end is cancelled, by Mauna if your sockets are joined or by your
  `CancelEnd`; answer them as usual. The model can call `end_call` again later.
