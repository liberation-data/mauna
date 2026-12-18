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

The message then does what it always does. One refused with a `Warning`, such as a `Speak` whose `text` isn't a
string, takes nothing back, and nor does `StartWorking` with the sound `none`, which only stops one. Other messages,
`StopWorking` and `AddWorkingSound` among them, leave the end pending. `CancelEnd` with no end pending is answered with
a `Warning`.

`Close` while an end is pending closes the socket as you asked, with neither `ConversationEnded` nor `EndCancelled`,
and an `EndAfterSpeech` after `Close` is ignored, as any message is. If speaking the goodbye fails, the socket closes
with 1011, as for any failed speech, and no `ConversationEnded` comes.

## Your app cancels it when the caller speaks

**The speak socket can't hear the caller.** The caller is heard on your listen socket (`/v1/listen`) or your
Realtime session, which Mauna doesn't link to your speak socket. So when your listen side hears the caller while an
end is pending, your app sends `CancelEnd` itself.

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

Mauna doesn't yet join the two sockets so that the caller's speech cancels the end by itself
([#56](https://github.com/liberation-data/mauna/issues/56)).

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
- **If the caller speaks in the grace window,** send `CancelEnd` and answer them as usual. The model can call
  `end_call` again later.
