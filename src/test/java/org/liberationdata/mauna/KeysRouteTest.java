package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.mauna.audio.Wavs;
import org.liberationdata.mauna.auth.Principal;
import org.liberationdata.mauna.auth.Scope;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.Transcript;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.keys.KeyRoutes;
import org.liberationdata.mauna.keys.KeyStore;
import org.liberationdata.mauna.socket.RefusalLog;
import tools.jackson.databind.JsonNode;

class KeysRouteTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final byte[] WAV = Wavs.pcm16(16000, 1, new float[1600]);

    @TempDir
    Path dir;

    private final FakeVoiceEngines engines = new FakeVoiceEngines(
            List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)))
            .transcribing(s -> new Transcript("Hi.", "en", List.of()));

    private Mauna start(String masterKey) throws Exception {
        return Mauna.start(new MaunaConfig("127.0.0.1", 0, masterKey, null, Set.of(), null, null, dir), engines);
    }

    private static HttpResponse<String> send(Mauna m, String method, String path, String auth, String json)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(m.url() + path)).method(method,
                json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (auth != null) b.header("Authorization", auth);
        if (json != null) b.header("Content-Type", "application/json");
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int listen(Mauna m, String auth) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(m.url() + "/v1/listen"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(WAV)).header("Content-Type", "audio/wav");
        if (auth != null) b.header("Authorization", auth);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static JsonNode json(HttpResponse<String> r) {
        assertEquals(200, r.statusCode(), r.body());
        return Reply.JSON.readTree(r.body());
    }

    private static String project(Mauna m, String auth) throws Exception {
        return json(send(m, "GET", "/v1/projects", auth, null)).get("projects").get(0).get("project_id").asString();
    }

    /** A socket's close code, once it closes. */
    private static CompletableFuture<Integer> openSocket(Mauna m, String auth) {
        CompletableFuture<Integer> closed = new CompletableFuture<>();
        URI uri = URI.create(m.url().replace("http", "ws") + "/v1/listen?encoding=linear16&sample_rate=16000");
        HTTP.newWebSocketBuilder().header("Authorization", auth).buildAsync(uri, new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                closed.complete(code);
                return null;
            }
        }).join();
        return closed;
    }

    @Test
    void theFirstKeyMadeOnAKeylessMaunaLocksItAndWorksAsDeepgramsWould() throws Exception {
        try (Mauna m = start(null)) {
            assertEquals(200, listen(m, null));   // keyless, on loopback
            String p = project(m, null);
            JsonNode made = json(send(m, "POST", "/v1/projects/" + p + "/keys", null,
                    "{\"comment\":\"kiosk\",\"scopes\":[\"member\"],\"tags\":[\"lobby\"],"
                            + "\"time_to_live_in_seconds\":3600}"));
            String secret = made.get("key").asString(), id = made.get("api_key_id").asString();
            assertEquals(40, secret.length());
            assertEquals(List.of("listen", "speak"), made.get("scopes").valueStream().map(JsonNode::asString).toList());
            assertTrue(made.has("expiration_date") && made.has("created"));
            assertEquals(401, listen(m, null));   // keyed now
            assertEquals(200, listen(m, "Token " + secret));
            assertEquals(403, send(m, "GET", "/v1/stats", "Token " + secret, null).statusCode());
            assertEquals(403, send(m, "GET", "/v1/projects/" + p + "/keys", "Token " + secret, null).statusCode());
            // A token minted from the key carries its scopes, and dies with it.
            String token = json(send(m, "POST", "/v1/auth/grant", "Token " + secret, null)).get("access_token")
                    .asString();
            assertEquals(200, listen(m, "Bearer " + token));
            KeyStore cli = new KeyStore(dir, InstantSource.system());
            String admin = cli.create("ops", EnumSet.of(Scope.ADMIN, Scope.LISTEN), List.of(), null).secret();
            Thread.sleep(1500);   // the server notices the file changed
            JsonNode list = json(send(m, "GET", "/v1/projects/" + p + "/keys", "Token " + admin, null));
            assertEquals(2, list.get("api_keys").size());
            assertEquals("operator", list.get("api_keys").get(0).get("member").get("member_id").asString());
            assertFalse(list.toString().contains(secret));
            JsonNode one = json(send(m, "GET", "/v1/projects/" + p + "/keys/" + id, "Token " + admin, null));
            assertEquals(id, one.get("item").get("member").get("api_key").get("api_key_id").asString());
            assertEquals("Successfully deleted the key", json(send(m, "DELETE", "/v1/projects/" + p + "/keys/" + id,
                    "Token " + admin, null)).get("message").asString());
            assertEquals(401, listen(m, "Token " + secret));
            assertEquals(401, listen(m, "Bearer " + token));
            assertEquals(404, send(m, "DELETE", "/v1/projects/" + p + "/keys/" + id, "Token " + admin, null)
                    .statusCode());
        }
    }

    @Test
    void revokingAKeyShutsTheSocketsItOpened() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            KeyStore cli = new KeyStore(dir, InstantSource.system());
            String other = cli.create("b", EnumSet.of(Scope.LISTEN), List.of(), null).secret();
            Thread.sleep(1500);
            // Over HTTP: at once.
            CompletableFuture<Integer> byHttp = openSocket(m, "Token " + other);
            String otherId = cli.list().stream().filter(k -> k.comment().equals("b")).findFirst().orElseThrow().id();
            assertEquals(200, send(m, "DELETE", "/v1/projects/" + p + "/keys/" + otherId, "Token sekrit", null)
                    .statusCode());
            assertEquals(1008, byHttp.get(5, TimeUnit.SECONDS));
            // From the command line: within a second or so.
            String third = cli.create("c", EnumSet.of(Scope.LISTEN), List.of(), null).secret();
            Thread.sleep(1500);
            CompletableFuture<Integer> byCli = openSocket(m, "Token " + third);
            cli.revoke(cli.list().stream().filter(k -> k.comment().equals("c")).findFirst().orElseThrow().id());
            assertEquals(1008, byCli.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aKeyCheckThatStopsTakingAKeyShutsTheSocketsItOpened() throws Exception {
        // as a Fornax4j server's key revoked in its keys file: with a data folder and without, as either runs the watch
        for (Path data : java.util.Arrays.asList(dir, null)) {
            Set<String> accepted = java.util.concurrent.ConcurrentHashMap.newKeySet();
            accepted.addAll(List.of("server-a", "server-b"));
            try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, data),
                    engines, org.liberationdata.mauna.auth.KeyCheck.accepting(accepted::contains), null)) {
                CompletableFuture<Integer> a = openSocket(m, "Token server-a"), b = openSocket(m, "Token server-b"),
                        own = openSocket(m, "Token sekrit");
                accepted.remove("server-a");
                assertEquals(1008, a.get(5, TimeUnit.SECONDS));
                Thread.sleep(2 * Mauna.KEY_CHECK.toMillis());
                // the others' keys still hold
                assertFalse(b.isDone());
                assertFalse(own.isDone());
                accepted.clear();
                assertEquals(1008, b.get(5, TimeUnit.SECONDS));
                assertFalse(own.isDone());
            }
        }
    }

    @Test
    void aTokenMintedWithAKeyCheckKeyDiesWithTheKeyAndShutsTheSocketsItOpened() throws Exception {
        Set<String> accepted = java.util.concurrent.ConcurrentHashMap.newKeySet();
        accepted.add("server-a");
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, null),
                engines, org.liberationdata.mauna.auth.KeyCheck.accepting(accepted::contains), null)) {
            String token = json(send(m, "POST", "/v1/auth/grant", "Token server-a", "{\"ttl_seconds\":600}"))
                    .get("access_token").asString();
            String byMaster = json(send(m, "POST", "/v1/auth/grant", "Token sekrit", "{\"ttl_seconds\":600}"))
                    .get("access_token").asString();
            CompletableFuture<Integer> header = openSocket(m, "Bearer " + token), own = openSocket(m, "Bearer " + byMaster);
            // as a browser sends it
            CompletableFuture<Integer> subprotocol = new CompletableFuture<>();
            HTTP.newWebSocketBuilder().subprotocols("bearer", token).buildAsync(URI.create(m.url().replace("http", "ws")
                    + "/v1/listen?encoding=linear16&sample_rate=16000"), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                    subprotocol.complete(code);
                    return null;
                }
            }).join();
            assertEquals(200, listen(m, "Bearer " + token));
            accepted.clear();
            assertEquals(1008, header.get(5, TimeUnit.SECONDS));
            assertEquals(1008, subprotocol.get(5, TimeUnit.SECONDS));
            assertEquals(401, listen(m, "Bearer " + token));
            // the master key can't be revoked: its token and socket go on
            assertFalse(own.isDone());
            assertEquals(200, listen(m, "Bearer " + byMaster));
        }
    }

    @Test
    void aKeyCheckKeyRevokedWhileItsKeyRequestIsSentMakesNoKey() throws Exception {
        // as a Fornax4j server's key, revoked while the client is still sending the body: asked again, as a per-user
        // key making one is, so a revoked key leaves nothing behind that lives on
        Set<String> accepted = java.util.concurrent.ConcurrentHashMap.newKeySet();
        accepted.add("server-a");
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, dir),
                engines, org.liberationdata.mauna.auth.KeyCheck.accepting(accepted::contains), null)) {
            String p = project(m, "Token sekrit");
            byte[] body = "{\"comment\":\"left behind\",\"scopes\":[\"admin\"]}".getBytes(
                    java.nio.charset.StandardCharsets.UTF_8);
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
                var out = s.getOutputStream();
                out.write(("POST /v1/projects/" + p + "/keys HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                        + "\r\nAuthorization: Token server-a\r\nContent-Type: application/json\r\nContent-Length: "
                        + body.length + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.write(body, 0, 5);
                out.flush();
                Thread.sleep(200);
                accepted.clear();
                out.write(body, 5, body.length - 5);
                out.flush();
                String status = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                        java.nio.charset.StandardCharsets.US_ASCII)).readLine();
                assertEquals("HTTP/1.1 401 Unauthorized", status);
            }
            assertTrue(new KeyStore(dir, InstantSource.system()).list().isEmpty());
        }
    }

    @Test
    void aPerUserAdminKeyRevokedWhileItsKeyRequestIsSentIsRefusedEvenToRead() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            KeyStore cli = new KeyStore(dir, InstantSource.system());
            KeyStore.Created admin = cli.create("a", EnumSet.of(Scope.ADMIN), List.of(), null);
            Thread.sleep(1500);
            assertEquals(200, send(m, "GET", "/v1/projects/" + p + "/keys", "Token " + admin.secret(), null)
                    .statusCode());
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
                var out = s.getOutputStream();
                out.write(("GET /v1/projects/" + p + "/keys HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                        + "\r\nAuthorization: Token " + admin.secret() + "\r\nContent-Length: 2\r\nConnection: close"
                        + "\r\n\r\n{").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.flush();
                Thread.sleep(200);
                cli.revoke(admin.key().id());
                Thread.sleep(1500);   // the key watch sees it
                out.write('}');
                out.flush();
                String status = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                        java.nio.charset.StandardCharsets.US_ASCII)).readLine();
                assertEquals("HTTP/1.1 401 Unauthorized", status);
            }
        }
    }

    @Test
    void aKeyRevokedWhileItsGrantRequestIsSentGetsNoToken() throws Exception {
        try (Mauna m = start("sekrit")) {
            KeyStore cli = new KeyStore(dir, InstantSource.system());
            KeyStore.Created member = cli.create("m", EnumSet.of(Scope.LISTEN), List.of(), null);
            Thread.sleep(1500);
            assertEquals(200, send(m, "POST", "/v1/auth/grant", "Token " + member.secret(), null).statusCode());
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
                var out = s.getOutputStream();
                out.write(("POST /v1/auth/grant HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                        + "\r\nAuthorization: Token " + member.secret() + "\r\nContent-Length: 2\r\nConnection: close"
                        + "\r\n\r\n{").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.flush();
                Thread.sleep(200);
                cli.revoke(member.key().id());
                Thread.sleep(1500);   // the key watch sees it
                out.write('}');
                out.flush();
                String status = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                        java.nio.charset.StandardCharsets.US_ASCII)).readLine();
                assertEquals("HTTP/1.1 401 Unauthorized", status);
            }
        }
    }

    @Test
    void routesRefuseWhatIsntThere() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            assertEquals(404, send(m, "GET", "/v1/projects/elsewhere/keys", "Token sekrit", null).statusCode());
            assertEquals(404, send(m, "GET", "/v1/projects/" + p + "/members", "Token sekrit", null).statusCode());
            assertEquals(405, send(m, "PUT", "/v1/projects/" + p + "/keys", "Token sekrit", "{}").statusCode());
            assertEquals(400, send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"a\",\"scopes\":[\"root\"]}").statusCode());
            assertEquals(400, send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"scopes\":[\"member\"]}").statusCode());
            assertEquals(400, send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"a\",\"scopes\":[\"member\"],\"expiration_date\":\"2030-01-01\","
                            + "\"time_to_live_in_seconds\":60}").statusCode());
            assertEquals(400, send(m, "GET", "/v1/projects/" + p + "/keys?status=gone", "Token sekrit", null)
                    .statusCode());
            assertEquals(401, send(m, "GET", "/v1/projects", null, null).statusCode());
        }
    }

    @Test
    void aMaunaWithoutADataFolderHasNoKeyRoutes() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            assertEquals(404, send(m, "GET", "/v1/projects/x/keys", "Token sekrit", null).statusCode());
            // The list still answers, so a client checking its key is told it is good; it holds no project.
            assertEquals(0, json(send(m, "GET", "/v1/projects", "Token sekrit", null)).get("projects").size());
        }
    }

    @Test
    void anyValidKeyMayListTheProjectsAsOnDeepgramButNoMore() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            KeyStore cli = new KeyStore(dir, InstantSource.system());
            String listen = cli.create("l", EnumSet.of(Scope.LISTEN), List.of(), null).secret();
            String speak = cli.create("s", EnumSet.of(Scope.SPEAK), List.of(), null).secret();
            Thread.sleep(1500);
            String token = json(send(m, "POST", "/v1/auth/grant", "Token " + listen, null)).get("access_token")
                    .asString();
            for (String auth : List.of("Token " + listen, "Token " + speak, "Bearer " + token)) {
                assertEquals(p, project(m, auth), auth);
                assertEquals(200, send(m, "HEAD", "/v1/projects", auth, null).statusCode(), auth);
                // Everything else under it still needs admin.
                assertEquals(403, send(m, "GET", "/v1/projects/" + p, auth, null).statusCode(), auth);
                assertEquals(403, send(m, "GET", "/v1/projects/" + p + "/keys", auth, null).statusCode(), auth);
                assertEquals(403, send(m, "DELETE", "/v1/projects", auth, null).statusCode(), auth);
                assertEquals(403, send(m, "POST", "/v1/projects", auth, "{}").statusCode(), auth);
                assertEquals(403, send(m, "POST", "/v1/projects/" + p + "/keys", auth,
                        "{\"comment\":\"x\",\"scopes\":[\"listen\"]}").statusCode(), auth);
                // Only the exact path lists: no spelling of a key route slips through with it.
                assertEquals(p, json(send(m, "GET", "/v1/projects?x=/keys", auth, null)).get("projects").get(0)
                        .get("project_id").asString(), auth);
                for (String path : List.of("/v1/projects/", "/v1/projects/" + p + "/", "/v1/projects/./" + p + "/keys",
                        "/v1/projects/" + p + "%2Fkeys", "/v1/projects;x/" + p + "/keys", "//v1/projects/" + p + "/keys",
                        "/v1/projects/" + p + "/usage/breakdown")) {
                    int status = send(m, "GET", path, auth, null).statusCode();
                    assertTrue(status >= 400 && status != 405, path + " gave " + status + " to " + auth);
                }
            }
            assertEquals(401, send(m, "GET", "/v1/projects", null, null).statusCode());
            assertEquals(401, send(m, "GET", "/v1/projects", "Token wrong", null).statusCode());
        }
    }

    @Test
    void aKeyThatStoppedWorkingCantListTheProjectsNorCanItsTokens() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            KeyStore cli = new KeyStore(dir, InstantSource.system());
            KeyStore.Created revoked = cli.create("r", EnumSet.of(Scope.LISTEN), List.of(), null);
            String expired = cli.create("e", EnumSet.of(Scope.LISTEN), List.of(), java.time.Instant.now()
                    .plusSeconds(3)).secret();
            Thread.sleep(1500);
            String token = json(send(m, "POST", "/v1/auth/grant", "Token " + revoked.secret(), "{\"ttl_seconds\":600}"))
                    .get("access_token").asString();
            String expiredsToken = json(send(m, "POST", "/v1/auth/grant", "Token " + expired,
                    "{\"ttl_seconds\":600}")).get("access_token").asString();
            assertEquals(p, project(m, "Bearer " + token));
            assertEquals(200, send(m, "DELETE", "/v1/projects/" + p + "/keys/" + revoked.key().id(), "Token sekrit",
                    null).statusCode());
            Thread.sleep(2000);   // the revoke noticed, and the other key past its expiry
            for (String auth : List.of("Token " + revoked.secret(), "Bearer " + token, "Token " + expired,
                    "Bearer " + expiredsToken)) {
                assertEquals(401, send(m, "GET", "/v1/projects", auth, null).statusCode(), auth);
                assertEquals(401, send(m, "HEAD", "/v1/projects", auth, null).statusCode(), auth);
            }
        }
    }

    @Test
    void aKeylessMaunaWithoutADataFolderListsNoProjectToAnyone() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            assertEquals(0, json(send(m, "GET", "/v1/projects", null, null)).get("projects").size());
            assertEquals(404, send(m, "GET", "/v1/projects/x/keys", null, null).statusCode());
        }
    }

    @Test
    void perUserKeysAloneLetMaunaBindBeyondLoopback() throws Exception {
        new KeyStore(dir, InstantSource.system()).create("a", EnumSet.of(Scope.LISTEN), List.of(), null);
        try (Mauna m = Mauna.start(new MaunaConfig("0.0.0.0", 0, null, null, Set.of(), null, null, dir), engines)) {
            assertTrue(m.port() > 0);
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Mauna.start(
                new MaunaConfig("0.0.0.0", 0, null, null, Set.of(), null, null, dir.resolve("empty")), engines));
    }

    @Test
    void aWrongMethodIsToldWhichWork() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            HttpResponse<String> r = send(m, "PUT", "/v1/projects/" + p + "/keys", "Token sekrit", "{}");
            assertEquals(405, r.statusCode());
            assertEquals("GET, POST", r.headers().firstValue("Allow").orElseThrow());
            r = send(m, "POST", "/v1/projects/" + p + "/keys/x", "Token sekrit", "{}");
            assertEquals(405, r.statusCode());
            assertEquals("GET, DELETE", r.headers().firstValue("Allow").orElseThrow());
            assertEquals("GET", send(m, "DELETE", "/v1/projects", "Token sekrit", null).headers().firstValue("Allow")
                    .orElseThrow());
        }
    }

    @Test
    void anAdminKeyHandsOutNoMoreThanItHas() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            KeyStore cli = new KeyStore(dir, InstantSource.system());
            String admin = cli.create("ops", EnumSet.of(Scope.ADMIN, Scope.LISTEN), List.of(), null).secret();
            Thread.sleep(1500);
            assertEquals(403, send(m, "POST", "/v1/projects/" + p + "/keys", "Token " + admin,
                    "{\"comment\":\"x\",\"scopes\":[\"member\"]}").statusCode());
            assertEquals(200, send(m, "POST", "/v1/projects/" + p + "/keys", "Token " + admin,
                    "{\"comment\":\"x\",\"scopes\":[\"listen\"]}").statusCode());
            // Its tokens use the voice only: no key routes (listing projects aside), no stats.
            String token = json(send(m, "POST", "/v1/auth/grant", "Token " + admin, null)).get("access_token")
                    .asString();
            assertEquals(403, send(m, "GET", "/v1/projects/" + p + "/keys", "Bearer " + token, null).statusCode());
            assertEquals(403, send(m, "GET", "/v1/stats", "Bearer " + token, null).statusCode());
            // The master may make an admin.
            assertEquals(200, send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"x\",\"scopes\":[\"admin\"]}").statusCode());
        }
    }

    @Test
    void pathsThatArentQuiteTheRoutesReachNothing() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            String id = json(send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"x\",\"scopes\":[\"listen\"]}")).get("api_key_id").asString();
            for (String path : List.of("/v1/projects/", "/v1/projects/" + p + "/", "/v1/projects/" + p + "/keys/",
                    "/v1/projects/" + p + "/keys/" + id + "/", "/v1/projects/" + p + "%2Fkeys",
                    "/v1/projects/" + p + "/keys/" + id + "%2F..", "/v1/projects/" + p + "/keys/..%2F" + id,
                    "/v1/projects/" + p + "/keys/not-a-uuid", "/v1/projects/" + p + "/keys/%00")) {
                int status = send(m, "DELETE", path, "Token sekrit", null).statusCode();
                assertTrue(status == 400 || status == 404 || status == 405, path + " gave " + status);
            }
            assertEquals(1, json(send(m, "GET", "/v1/projects/" + p + "/keys", "Token sekrit", null)).get("api_keys")
                    .size());
        }
    }

    @Test
    void aKeyThatExpiresShutsItsSocketsAndThoseOfItsTokens() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            JsonNode made = json(send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"x\",\"scopes\":[\"listen\"],\"time_to_live_in_seconds\":3}"));
            String secret = made.get("key").asString();
            String token = json(send(m, "POST", "/v1/auth/grant", "Token " + secret, null)).get("access_token")
                    .asString();
            CompletableFuture<Integer> byKey = openSocket(m, "Token " + secret);
            CompletableFuture<Integer> byToken = openSocket(m, "Bearer " + token);
            assertEquals(1008, byKey.get(10, TimeUnit.SECONDS));
            assertEquals(1008, byToken.get(10, TimeUnit.SECONDS));
            assertEquals(401, listen(m, "Bearer " + token));
        }
    }

    @Test
    void revokingAKeyShutsTheSocketsItsTokensOpened() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            JsonNode made = json(send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"x\",\"scopes\":[\"listen\"]}"));
            String token = json(send(m, "POST", "/v1/auth/grant", "Token " + made.get("key").asString(), null))
                    .get("access_token").asString();
            CompletableFuture<Integer> byToken = openSocket(m, "Bearer " + token);
            assertEquals(200, send(m, "DELETE", "/v1/projects/" + p + "/keys/" + made.get("api_key_id").asString(),
                    "Token sekrit", null).statusCode());
            assertEquals(1008, byToken.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void deletingTheKeyFileLeavesAKeyedMaunaKeyed() throws Exception {
        new KeyStore(dir, InstantSource.system()).create("a", EnumSet.of(Scope.LISTEN), List.of(), null);
        try (Mauna m = start(null)) {
            assertEquals(401, listen(m, null));
            java.nio.file.Files.delete(dir.resolve("keys.json"));
            Thread.sleep(1500);
            assertEquals(401, listen(m, null));
        }
    }

    @Test
    void aKeyThatExpiresCantMakeOneThatOutlivesIt() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            JsonNode admin = json(send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"ops\",\"scopes\":[\"admin\"],\"time_to_live_in_seconds\":3600}"));
            String auth = "Token " + admin.get("key").asString(), limit = admin.get("expiration_date").asString();
            for (String lifetime : List.of("", ",\"time_to_live_in_seconds\":7200",
                    ",\"expiration_date\":\"2999-01-01\"")) {
                HttpResponse<String> r = send(m, "POST", "/v1/projects/" + p + "/keys", auth,
                        "{\"comment\":\"x\",\"scopes\":[\"listen\"]" + lifetime + "}");
                assertEquals(400, r.statusCode(), lifetime);
                assertTrue(r.body().contains(limit), r.body());
            }
            assertEquals(200, send(m, "POST", "/v1/projects/" + p + "/keys", auth,
                    "{\"comment\":\"x\",\"scopes\":[\"listen\"],\"time_to_live_in_seconds\":60}").statusCode());
            // The master is unaffected.
            assertEquals(200, send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"y\",\"scopes\":[\"listen\"]}").statusCode());
        }
    }

    @Test
    void aKeyRevokedFromTheCommandLineDeletesNoneBeforeTheServerNotices() {
        KeyStore server = new KeyStore(dir, InstantSource.system()), cli = new KeyStore(dir, InstantSource.system());
        String admin = cli.create("ops", EnumSet.of(Scope.ADMIN), List.of(), null).key().id();
        String other = cli.create("kiosk", EnumSet.of(Scope.LISTEN), List.of(), null).key().id();
        server.refresh();
        cli.revoke(admin);
        Reply r = new KeyRoutes(server, stopped -> {}).handle("DELETE", "/v1/projects/" + server.projectId()
                + "/keys/" + other, java.util.Map.of(), new byte[0], new Principal(admin, EnumSet.of(Scope.ADMIN),
                admin));
        assertEquals(401, r.status());
        assertTrue(cli.get(other).isPresent());
    }

    @Test
    void aKeyWithAllTheTagsAndCommentAllowedFitsTheBody() throws Exception {
        // 20 tags of 64 characters and a comment of 256, each three bytes in UTF-8: over 4 KiB.
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            String tag = "\"" + "\u20ac".repeat(64) + "\"";
            String json = "{\"comment\":\"" + "\u20ac".repeat(256) + "\",\"scopes\":[\"listen\"],\"tags\":["
                    + String.join(",", java.util.Collections.nCopies(20, tag)) + "]}";
            assertEquals(200, send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit", json).statusCode());
        }
    }

    @Test
    void theListIsFilteredByStatus() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"lives\",\"scopes\":[\"listen\"]}");
            send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"dies\",\"scopes\":[\"listen\"],\"time_to_live_in_seconds\":1}");
            Thread.sleep(1200);
            for (String[] want : List.of(new String[] {"active", "lives"}, new String[] {"expired", "dies"})) {
                JsonNode keys = json(send(m, "GET", "/v1/projects/" + p + "/keys?status=" + want[0], "Token sekrit",
                        null)).get("api_keys");
                assertEquals(1, keys.size(), want[0]);
                assertEquals(want[1], keys.get(0).get("api_key").get("comment").asString());
            }
            assertEquals(2, json(send(m, "GET", "/v1/projects/" + p + "/keys", "Token sekrit", null)).get("api_keys")
                    .size());
        }
    }

    @Test
    void usageIsCountedPerKeyAndReportedAsDeepgramsBreakdown() throws Exception {
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            String secret = json(send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"a\",\"scopes\":[\"listen\"]}")).get("key").asString();
            String id = json(send(m, "GET", "/v1/projects/" + p + "/keys", "Token sekrit", null)).get("api_keys")
                    .get(0).get("api_key").get("api_key_id").asString();
            assertEquals(200, listen(m, "Token " + secret));
            assertEquals(200, listen(m, "Token sekrit"));
            // Refused, so not served: not counted, as Deepgram bills only what it transcribes.
            assertEquals(400, HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/listen"))
                    .POST(HttpRequest.BodyPublishers.ofString("not audio")).header("Content-Type", "audio/wav")
                    .header("Authorization", "Token " + secret).build(), HttpResponse.BodyHandlers.ofString())
                    .statusCode());
            JsonNode r = json(send(m, "GET", "/v1/projects/" + p + "/usage/breakdown?grouping=accessor", "Token sekrit",
                    null));
            JsonNode rows = r.get("results");
            assertEquals(2, rows.size(), r.toString());
            JsonNode mine = rows.get(0).get("grouping").get("accessor").asString().equals(id) ? rows.get(0) : rows.get(1);
            assertEquals(id, mine.get("grouping").get("accessor").asString());
            assertEquals(1, mine.get("requests").asLong());
            assertEquals(0.1 / 3600, mine.get("hours").asDouble(), 1e-9);   // 1600 samples at 16 kHz
            assertEquals(400, send(m, "GET", "/v1/projects/" + p + "/usage/breakdown?grouping=models", "Token sekrit",
                    null).statusCode());
            assertEquals(400, send(m, "GET", "/v1/projects/" + p + "/usage/breakdown?start=yesterday", "Token sekrit",
                    null).statusCode());
            assertEquals(400, send(m, "GET", "/v1/projects/" + p + "/usage/breakdown?diarize=true", "Token sekrit",
                    null).statusCode());
            assertEquals(405, send(m, "POST", "/v1/projects/" + p + "/usage/breakdown", "Token sekrit", "{}")
                    .statusCode());
            assertEquals(403, send(m, "GET", "/v1/projects/" + p + "/usage/breakdown", "Token " + secret, null)
                    .statusCode());
        }
        // Kept across a restart.
        try (Mauna m = start("sekrit")) {
            String p = project(m, "Token sekrit");
            assertEquals(2, json(send(m, "GET", "/v1/projects/" + p + "/usage/breakdown", "Token sekrit", null))
                    .get("results").get(0).get("requests").asLong());
        }
    }

    /** A socket that opened, as the client holds it, or the HTTP status that refused it. */
    private static Object trySocket(Mauna m, String auth) {
        URI uri = URI.create(m.url().replace("http", "ws") + "/v1/listen?encoding=linear16&sample_rate=16000");
        try {
            return HTTP.newWebSocketBuilder().header("Authorization", auth).buildAsync(uri, new WebSocket.Listener() {})
                    .join();
        } catch (java.util.concurrent.CompletionException e) {
            if (e.getCause() instanceof java.net.http.WebSocketHandshakeException h) return h.getResponse().statusCode();
            throw e;
        }
    }

    /** The warnings the socket limit's refusals log while {@code body} runs, as their messages. */
    private static List<String> refusalWarningsDuring(Runnable body) {
        Logger logger = Logger.getLogger(RefusalLog.class.getName());
        List<String> messages = Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getLevel() == Level.WARNING) messages.add(record.getMessage());
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try {
            body.run();
        } finally {
            logger.removeHandler(handler);
        }
        return List.copyOf(messages);
    }

    @Test
    void aKeyAndTheTokensItMintedShareItsSocketLimitAndAClosedSocketFreesItsPlace() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, dir, 2, 3),
                engines)) {
            String p = project(m, "Token sekrit");
            String secret = json(send(m, "POST", "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"kiosk\",\"scopes\":[\"member\"]}")).get("key").asString();
            String token = json(send(m, "POST", "/v1/auth/grant", "Token " + secret, null)).get("access_token")
                    .asString();
            WebSocket first = (WebSocket) trySocket(m, "Token " + secret);
            assertTrue(trySocket(m, "Bearer " + token) instanceof WebSocket);
            List<String> warnings = refusalWarningsDuring(() -> {
                assertEquals(429, trySocket(m, "Token " + secret), "the key's token took its second place");
                assertEquals(429, trySocket(m, "Bearer " + token));
                // the master key has its own
                for (int i = 0; i < 3; i++) assertTrue(trySocket(m, "Token sekrit") instanceof WebSocket);
                assertEquals(429, trySocket(m, "Token sekrit"));
            });
            assertEquals(2, warnings.size(), "a line for each key's first refusal, the rest left to a summary: "
                    + warnings);
            assertTrue(warnings.get(0).startsWith("key "), warnings.get(0));
            assertTrue(warnings.get(1).startsWith("the master key "), warnings.get(1));
            for (String w : warnings)
                assertFalse(w.contains(secret) || w.contains(token) || w.contains("sekrit"), "no secret: " + w);

            first.sendClose(1000, "").join();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            Object again;
            do {
                again = trySocket(m, "Token " + secret);
            } while (!(again instanceof WebSocket) && System.nanoTime() < until);
            assertTrue(again instanceof WebSocket, "a place again once one closed: " + again);
        }
    }

    @Test
    void aLimitOfZeroIsNone() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, dir, 0, 0),
                engines)) {
            for (int i = 0; i < 20; i++) assertTrue(trySocket(m, "Token sekrit") instanceof WebSocket, "socket " + i);
        }
    }
}
