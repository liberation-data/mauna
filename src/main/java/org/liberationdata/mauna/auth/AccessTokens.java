package org.liberationdata.mauna.auth;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BooleanSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.liberationdata.mauna.http.Reply;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Short-lived tokens, as {@code /v1/auth/grant} mints them: JSON Web Tokens (HS256) signed with a secret made when
 * Mauna starts and never stored, so a restart revokes every token. A token carries its holder's name and scopes and
 * when it expires; nothing is kept per token, but for one tied to a check (what let its minter in, when that can
 * change: {@link Access#stillValid}): that check, under a random id the token carries, until the token expires.
 */
public final class AccessTokens {

    /** Deepgram's default life for a grant. */
    public static final Duration DEFAULT_TTL = Duration.ofSeconds(30);
    /** Deepgram's longest. */
    public static final Duration MAX_TTL = Duration.ofHours(1);

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();
    private static final String HEADER = B64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    /**
     * The most tokens tied to a key's re-check alive at once: each costs a few hundred bytes until it expires, so this
     * keeps that memory to some tens of megabytes. Past it, such a key mints no more until some expire.
     */
    static final int MAX_HELD = 100_000;

    private final SecretKeySpec key;
    private final InstantSource clock;
    private final SecureRandom random = new SecureRandom();
    /** By grant id, each token's tie, until the token expires; guarded by itself, as is {@link #expiring}. */
    private final Map<String, Held> held = new HashMap<>();
    private final PriorityQueue<Held> expiring = new PriorityQueue<>(Comparator.comparingLong(Held::expiresMs));

    private record Held(String id, BooleanSupplier check, long expiresMs) {}

    /** With a fresh random secret. */
    public AccessTokens(InstantSource clock) {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        this.key = new SecretKeySpec(secret, "HmacSHA256");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * A token for {@code holder} with these scopes, living {@code ttl}.
     *
     * @throws IllegalArgumentException for a ttl that isn't positive or is over {@link #MAX_TTL}
     */
    public String mint(String holder, Set<Scope> scopes, Duration ttl) { return mint(holder, scopes, null, ttl); }

    /**
     * A token for {@code holder}, minted from a per-user key: it works only while that key does.
     *
     * @param keyId the key, or null for none
     * @throws IllegalArgumentException for a ttl that isn't positive or is over {@link #MAX_TTL}
     */
    public String mint(String holder, Set<Scope> scopes, String keyId, Duration ttl) {
        return mint(holder, scopes, keyId, null, ttl);
    }

    /**
     * A token for {@code holder}, tied to what let its minter in: it works only while {@code tie} says yes, and
     * {@link #verify} gives that check to what the token opens.
     *
     * @param keyId the per-user key, or null for none
     * @param tie   what the token is tied to ({@link Access#stillValid}), or null for none
     * @throws IllegalArgumentException for a ttl that isn't positive or is over {@link #MAX_TTL}
     * @throws IllegalStateException    with {@link #MAX_HELD} such tokens alive already
     */
    public String mint(String holder, Set<Scope> scopes, String keyId, BooleanSupplier tie, Duration ttl) {
        if (ttl.isNegative() || ttl.isZero() || ttl.compareTo(MAX_TTL) > 0)
            throw new IllegalArgumentException("a token lives more than 0 and at most " + MAX_TTL.toSeconds() + " seconds");
        Instant now = clock.instant();
        ObjectNode claims = Reply.JSON.createObjectNode();
        claims.put("sub", holder);
        claims.put("scope", String.join(" ", scopes.stream().map(s -> s.name().toLowerCase(Locale.ROOT)).sorted().toList()));
        if (keyId != null) claims.put("kid", keyId);
        if (tie != null) claims.put("gid", hold(tie, now.plus(ttl).toEpochMilli()));
        claims.put("iat", now.getEpochSecond());
        // milliseconds, so a sub-second ttl is kept; exp in seconds is rounded up, as JWT readers expect
        claims.put("exp_ms", now.plus(ttl).toEpochMilli());
        claims.put("exp", (now.plus(ttl).toEpochMilli() + 999) / 1000);
        String body = HEADER + "." + B64.encodeToString(Reply.JSON.writeValueAsBytes(claims));
        return body + "." + B64.encodeToString(sign(body));
    }

    /**
     * The holder of a token this server minted, that hasn't expired, and whose tie, if it has one, holds; with that
     * tie as what is asked again ({@link Access#stillValid}), kept even once the token expires: a socket outlives its
     * token. A per-user key's id it carries is the caller's to check ({@link Authenticator}).
     */
    public Optional<Access> verify(String token) {
        JsonNode claims = signed(token);
        if (claims == null || clock.instant().toEpochMilli() >= claims.path("exp_ms").asLong(0)) return Optional.empty();
        String gid = claims.path("gid").asString(null);
        BooleanSupplier tie = gid == null ? null : check(gid);
        if (gid != null && !holds(tie)) return Optional.empty();
        Set<Scope> scopes = EnumSet.noneOf(Scope.class);
        for (String s : claims.path("scope").asString("").split(" ")) {
            if (s.isEmpty()) continue;
            try {
                scopes.add(Scope.valueOf(s.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException unknown) {
                // a scope this version doesn't know grants nothing
            }
        }
        return Optional.of(new Access(new Principal(claims.path("sub").asString("token"), scopes,
                claims.path("kid").asString(null)), tie));
    }

    /** The claims of a token this server signed, expired or not, or null. */
    private JsonNode signed(String token) {
        int dot = token.lastIndexOf('.');
        if (dot < 0 || !token.startsWith(HEADER + ".")) return null;
        byte[] given;
        try {
            given = B64D.decode(token.substring(dot + 1));
        } catch (IllegalArgumentException e) {
            return null;
        }
        String body = token.substring(0, dot);
        if (!MessageDigest.isEqual(sign(body), given)) return null;
        try {
            return Reply.JSON.readTree(B64D.decode(body.substring(HEADER.length() + 1)));
        } catch (RuntimeException e) {
            return null;   // signed by us, so can't happen; refuse rather than guess
        }
    }

    /** Keeps {@code check} under a fresh random id until {@code expiresMs}, dropping those expired first. */
    private String hold(BooleanSupplier check, long expiresMs) {
        byte[] id = new byte[16];
        random.nextBytes(id);
        Held h = new Held(B64.encodeToString(id), check, expiresMs);
        synchronized (held) {
            long now = clock.instant().toEpochMilli();
            while (!expiring.isEmpty() && expiring.peek().expiresMs() <= now) held.remove(expiring.poll().id());
            if (held.size() >= MAX_HELD)
                throw new IllegalStateException("too many tokens alive from keys that can be revoked; try again later");
            held.put(h.id(), h);
            expiring.add(h);
        }
        return h.id();
    }

    /** The re-check kept under {@code gid}, or null once its token has expired. */
    private BooleanSupplier check(String gid) {
        synchronized (held) {
            Held h = held.get(gid);
            return h == null ? null : h.check();
        }
    }

    /** A check missing or failing is a no: a token whose key can't be checked opens nothing. */
    private static boolean holds(BooleanSupplier check) {
        if (check == null) return false;
        try {
            return check.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private byte[] sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(body.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new AssertionError("every JDK has HmacSHA256", e);
        }
    }
}
