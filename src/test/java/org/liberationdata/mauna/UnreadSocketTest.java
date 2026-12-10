package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.liberationdata.mauna.engine.Audio;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.http.Reply;

/** A client that keeps sending and never reads: Mauna drops it rather than queue its replies without limit. */
class UnreadSocketTest {

    /** A masked text frame, as a client must send one. */
    private static byte[] frame(String text) {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[2 + 4 + payload.length];
        out[0] = (byte) 0x81;
        out[1] = (byte) (0x80 | payload.length);   // short payloads only
        byte[] mask = {1, 2, 3, 4};
        System.arraycopy(mask, 0, out, 2, 4);
        for (int i = 0; i < payload.length; i++) out[6 + i] = (byte) (payload[i] ^ mask[i % 4]);
        return out;
    }

    @Test
    @Timeout(60)
    void aClientThatNeverReadsIsDropped() throws Exception {
        FakeVoiceEngines engines = new FakeVoiceEngines(
                List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(t -> new Audio(new float[24], 24000));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines); Socket s = new Socket()) {
            s.setReceiveBufferSize(4096);   // before connecting, so the window stays small
            s.connect(new java.net.InetSocketAddress("127.0.0.1", m.port()));
            OutputStream out = s.getOutputStream();
            out.write(("GET /v1/speak HTTP/1.1\r\nHost: 127.0.0.1:" + m.port() + "\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: "
                    + Base64.getEncoder().encodeToString(new byte[16]) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            // Read the handshake's answer, then nothing more.
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) head.append((char) in.read());
            assertTrue(head.toString().startsWith("HTTP/1.1 101"), head.toString());
            // Each unknown message earns a Warning the client never reads.
            byte[] unknown = frame("{\"type\":\"Nonsense\"}");
            byte[] burst = new byte[unknown.length * 1000];
            for (int i = 0; i < 1000; i++) System.arraycopy(unknown, 0, burst, i * unknown.length, unknown.length);
            // The writes run apart, since a write the server never reads blocks; the test waits for the server to hang
            // up, and closes the socket itself if it doesn't, which ends a blocked write.
            CompletableFuture<Long> dropped = CompletableFuture.supplyAsync(() -> {
                long began = System.nanoTime();
                try {
                    for (int i = 0; i < 2000; i++) {   // up to two million messages: far past the cap and any buffers
                        out.write(burst);
                        out.flush();
                    }
                    return -1L;
                } catch (IOException e) {
                    return (System.nanoTime() - began) / 1_000_000;   // the server hung up: a reset or a broken pipe
                }
            });
            // By the cap, not a timer: this socket's idle limit is SPEAK_IDLE (20 min), and a client that keeps sending
            // is never idle anyway. The wait is the length of Mauna's shortest timers (SPEAK_WRITE_STALL, LISTEN_IDLE and
            // Jetty's default, all 15 s), so a timer's doing could not pass for the cap's. How soon the cap is reached is
            // only how fast the server works through the messages that fill it and the socket buffers, which a loaded
            // machine slows several times.
            long limit = Mauna.SPEAK_WRITE_STALL.toMillis();
            long ms;
            try {
                ms = dropped.get(limit, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                s.shutdownOutput();   // ends the blocked write; the socket closes with the try
                ms = Long.MAX_VALUE;
            }
            assertTrue(ms >= 0, "Mauna kept queueing replies for a client that never reads");
            assertTrue(ms < limit, "not dropped within " + limit + " ms: the unwritten-replies cap was not reached in time");
        }
    }

    /** What is written counts no more: a client that reads is never dropped, however much it is sent in all. */
    @Test
    @Timeout(60)
    void aClientThatReadsIsKept() throws Exception {
        FakeVoiceEngines engines = new FakeVoiceEngines(
                List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(t -> new Audio(new float[24], 24000));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            LinkedBlockingQueue<String> heard = new LinkedBlockingQueue<>();
            WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(
                    URI.create(m.url().replace("http", "ws") + "/v1/speak"), new WebSocket.Listener() {
                        private final StringBuilder part = new StringBuilder();

                        @Override
                        public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                            part.append(data);
                            if (last) {
                                heard.add(part.toString());
                                part.setLength(0);
                            }
                            w.request(1);
                            return null;
                        }
                    }).join();
            assertEquals("Metadata", type(heard));
            ws.sendText("{\"type\":\"Nonsense\"}", true).join();
            String warning = heard.poll(10, TimeUnit.SECONDS);
            assertEquals("Warning", Reply.JSON.readTree(warning).get("type").asString());
            // Twice the cap in all, read as it comes: were written replies still counted, this would be dropped.
            long sent = warning.getBytes(StandardCharsets.UTF_8).length;
            while (sent <= 2 * ProtocolSocket.MAX_UNWRITTEN_BYTES) {
                ws.sendText("{\"type\":\"Nonsense\"}", true).join();
                assertEquals("Warning", type(heard));
                sent += warning.getBytes(StandardCharsets.UTF_8).length;
            }
            ws.sendText("{\"type\":\"Speak\",\"text\":\"Hello.\"}", true).join();
            ws.sendText("{\"type\":\"Flush\"}", true).join();
            assertEquals("Flushed", type(heard));
            ws.sendClose(1000, "").join();
        }
    }

    private static String type(LinkedBlockingQueue<String> heard) throws InterruptedException {
        String t = heard.poll(10, TimeUnit.SECONDS);
        if (t == null) throw new AssertionError("nothing heard");
        return Reply.JSON.readTree(t).get("type").asString();
    }

    @Test
    @Timeout(60)
    void aClientThatStopsReadingMidUtteranceIsDroppedSoonDespiteTheLongIdleLimit() throws Exception {
        // Two minutes of speech: more than any socket buffers hold, so the write stalls once the client stops reading.
        FakeVoiceEngines engines = new FakeVoiceEngines(
                List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(t -> new Audio(new float[24000 * 120], 24000));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines); Socket s = new Socket()) {
            s.setReceiveBufferSize(4096);
            s.connect(new java.net.InetSocketAddress("127.0.0.1", m.port()));
            OutputStream out = s.getOutputStream();
            out.write(("GET /v1/speak?encoding=linear16&sample_rate=24000 HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                    + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(new byte[16]) + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.write(frame("{\"type\":\"Speak\",\"text\":\"Hello.\"}"));
            out.write(frame("{\"type\":\"Flush\"}"));
            out.flush();
            long began = System.nanoTime();
            // Read nothing past the stall limit, then drain: a dropped socket ends; a held one would still be open.
            Thread.sleep(Mauna.SPEAK_WRITE_STALL.plusSeconds(3).toMillis());
            s.setSoTimeout(5_000);
            InputStream in = s.getInputStream();
            byte[] buf = new byte[1 << 16];
            boolean ended = false;
            try {
                while (in.read(buf) >= 0) { /* what was written before the stall */ }
                ended = true;
            } catch (java.net.SocketException e) {
                ended = true;   // reset
            } catch (java.net.SocketTimeoutException e) {
                ended = false;
            }
            assertTrue(ended, "still open " + (System.nanoTime() - began) / 1_000_000 + " ms after the write stalled");
        }
    }
}
