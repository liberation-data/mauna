package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.mauna.keys.KeysCommand;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MaunaTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final FakeVoiceEngines ENGINES = new FakeVoiceEngines(List.of());

    private static HttpResponse<String> send(String url, String method) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void healthSaysOk() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), ENGINES)) {
            HttpResponse<String> r = send(mauna.url() + "/health", "GET");
            assertEquals(200, r.statusCode());
            assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("{\"status\":\"ok\",\"version\":\"dev\"}", r.body());
        }
    }

    @Test
    void healthRefusesOtherMethods() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), ENGINES)) {
            HttpResponse<String> r = send(mauna.url() + "/health", "POST");
            assertEquals(405, r.statusCode());
            assertEquals("GET, HEAD", r.headers().firstValue("Allow").orElseThrow());
        }
    }

    @Test
    void healthAnswersHeadWithNoBody() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), ENGINES)) {
            HttpResponse<String> r = send(mauna.url() + "/health", "HEAD");
            assertEquals(200, r.statusCode());
            assertEquals("", r.body());
        }
    }

    @Test
    void unknownRouteIsNotFound() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), ENGINES)) {
            HttpResponse<String> r = send(mauna.url() + "/v1/nothing", "GET");
            assertEquals(404, r.statusCode());
            assertTrue(r.body().contains("err_msg"));
        }
    }

    @Test
    void portZeroPicksAFreePortAndUrlNamesIt() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), ENGINES)) {
            assertTrue(mauna.port() > 0);
            assertEquals("http://127.0.0.1:" + mauna.port(), mauna.url());
        }
    }

    @Test
    void ipv6LoopbackUrlIsBracketed() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("::1", 0, null), ENGINES)) {
            assertTrue(mauna.url().startsWith("http://[") && mauna.url().endsWith("]:" + mauna.port()), mauna.url());
            assertEquals(200, send(mauna.url() + "/health", "GET").statusCode());
        }
    }

    @Test
    void refusesANonLoopbackAddressWithoutAKey() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Mauna.start(new MaunaConfig("0.0.0.0", 0, null), ENGINES));
        assertTrue(e.getMessage().contains("MAUNA_API_KEY"), e.getMessage());
    }

    // Every spelling of a wildcard, an IPv4-mapped one, and a link-local address reach beyond this machine.
    @ParameterizedTest
    @ValueSource(strings = {"::", "0", "::ffff:0.0.0.0", "[::]", "169.254.1.1", "fe80::1", "192.0.2.1"})
    void refusesEveryNonLoopbackSpellingWithoutAKey(String host) {
        assertThrows(IllegalArgumentException.class, () -> Mauna.start(new MaunaConfig(host, 0, null), ENGINES));
    }

    @Test
    void ipv4MappedLoopbackIsLoopback() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("::ffff:127.0.0.1", 0, null), ENGINES)) {
            assertEquals("http://127.0.0.1:" + mauna.port(), mauna.url());
        }
    }

    @Test
    void bindsANonLoopbackAddressWithAKey() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("0.0.0.0", 0, "a-master-key"), ENGINES)) {
            assertEquals(200, send("http://127.0.0.1:" + mauna.port() + "/health", "GET").statusCode());
        }
    }

    @Test
    void localhostIsLoopbackAndNeedsNoKey() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("localhost", 0, null), ENGINES)) {
            assertEquals(200, send(mauna.url() + "/health", "GET").statusCode());
        }
    }

    @Test
    void refusesAnAddressThatDoesNotResolve() {
        assertThrows(IllegalArgumentException.class,
                () -> Mauna.start(new MaunaConfig("no-such-host.invalid", 0, null), ENGINES));
    }

    @Test
    void aPortInUseFailsToStart() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            assertThrows(IOException.class,
                    () -> Mauna.start(new MaunaConfig("127.0.0.1", taken.getLocalPort(), null), ENGINES));
        }
    }

    @Test
    void closeTwiceIsHarmless() throws Exception {
        Mauna mauna = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), ENGINES);
        mauna.close();
        mauna.close();
        assertFalse(mauna.url().isEmpty());
    }

    @Test
    void stoppingTheWatcherLetsATickUnderWayFinishUninterruptedAndWaitsForIt() throws Exception {
        // A flush interrupted mid-write fails (ClosedByInterruptException), and close's own flush would race it.
        CountDownLatch ticking = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(), finished = new AtomicBoolean();
        Mauna.Ticker ticker = new Mauna.Ticker("test", Duration.ofMillis(1), () -> {
            ticking.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                interrupted.set(true);
                return;
            }
            finished.set(true);
        });
        ticking.await();
        Thread stopper = Thread.ofVirtual().start(ticker::stop);
        stopper.join(Duration.ofMillis(200));
        assertTrue(stopper.isAlive(), "stop waits for the tick under way");
        release.countDown();
        stopper.join();
        assertFalse(interrupted.get());
        assertTrue(finished.get());
    }

    @Test
    void refusesNoEngines() {
        assertThrows(NullPointerException.class, () -> Mauna.start(new MaunaConfig("127.0.0.1", 0, null), null));
    }

    @Test
    void servesFromTheEnginesItWasGiven() throws Exception {
        try (Mauna mauna = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), ENGINES)) {
            assertSame(ENGINES, mauna.engines());
        }
    }

    private static MaunaConfig withData(Path dir, int port) {
        return new MaunaConfig("127.0.0.1", port, null, null, Set.of(), null, null, dir);
    }

    @Test
    void aSecondMaunaOnTheSameDataFolderIsRefused(@TempDir Path dir) throws Exception {
        try (Mauna _ = Mauna.start(withData(dir, 0), ENGINES)) {
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> Mauna.start(withData(dir, 0), ENGINES));
            assertTrue(e.getMessage().contains("another Mauna is using the data folder " + dir), e.getMessage());
            assertTrue(e.getMessage().contains("MAUNA_DATA_DIR"), e.getMessage());
        }
    }

    @Test
    void theDataFolderIsFreeOnceClosed(@TempDir Path dir) throws Exception {
        Mauna.start(withData(dir, 0), ENGINES).close();
        Mauna.start(withData(dir, 0), ENGINES).close();
    }

    @Test
    void aStartThatFailsLetsTheDataFolderGo(@TempDir Path dir) throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            assertThrows(IOException.class, () -> Mauna.start(withData(dir, taken.getLocalPort()), ENGINES));
        }
        Mauna.start(withData(dir, 0), ENGINES).close();
    }

    @Test
    void theKeysCommandWorksOnAFolderInUse(@TempDir Path dir) throws Exception {
        try (Mauna _ = Mauna.start(withData(dir, 0), ENGINES)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PrintStream print = new PrintStream(out, true, StandardCharsets.UTF_8);
            assertEquals(0, KeysCommand.run(List.of("create", "--scope", "listen", "--comment", "x"), dir, print,
                    print));
            String id = out.toString(StandardCharsets.UTF_8).lines().filter(l -> l.startsWith("id:")).findFirst()
                    .orElseThrow().substring(3).strip();
            assertEquals(0, KeysCommand.run(List.of("list"), dir, print, print));
            assertEquals(0, KeysCommand.run(List.of("revoke", id), dir, print, print));
        }
    }
}
