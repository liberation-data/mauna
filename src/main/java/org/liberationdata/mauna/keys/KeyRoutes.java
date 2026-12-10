package org.liberationdata.mauna.keys;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.liberationdata.mauna.auth.Principal;
import org.liberationdata.mauna.auth.Scope;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.usage.Usage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Deepgram's key routes, over the {@link KeyStore}, so tools written for Deepgram's Manage API can manage Mauna's keys:
 * {@code GET /v1/projects}, {@code GET /v1/projects/{id}}, and under it {@code GET} and {@code POST /keys},
 * {@code GET} and {@code DELETE /keys/{key_id}}. Mauna has one project, the store's. Listing the projects takes any
 * valid key ({@link #projects}); for the rest, whoever calls must already be allowed to manage keys, and makes none
 * with a scope it lacks, nor, if its key expires, one that outlives it: an admin key that can't speak can't make one
 * that can, and one that expires tomorrow can't make one that never does.
 */
public final class KeyRoutes {

    /** The longest comment kept. */
    static final int MAX_COMMENT = 256;
    /** The most tags, and the longest. */
    static final int MAX_TAGS = 20, MAX_TAG = 64;

    private final KeyStore store;
    private final Consumer<Set<String>> stopped;
    private final Usage usage;

    /** @param stopped told which keys stopped working, so their open sockets can be shut */
    public KeyRoutes(KeyStore store, Consumer<Set<String>> stopped) { this(store, stopped, null); }

    /** @param usage what was used, for Deepgram's usage breakdown, or null for none */
    public KeyRoutes(KeyStore store, Consumer<Set<String>> stopped, Usage usage) {
        this.usage = usage;
        this.store = Objects.requireNonNull(store, "store");
        this.stopped = Objects.requireNonNull(stopped, "stopped");
    }

    /** Whether a path is one of these routes. */
    public static boolean routes(String path) {
        return path.equals("/v1/projects") || path.startsWith("/v1/projects/");
    }

    /**
     * The methods a route takes, by its shape, for a 405's {@code Allow} header.
     *
     * @param path one of these routes
     */
    public static String allowed(String path) {
        String[] parts = parts(path);
        if (parts.length > 2 && parts[2].equals("usage")) return "GET";
        return switch (parts.length) {
            case 1, 2 -> "GET";
            case 3 -> "GET, POST";
            default -> "GET, DELETE";
        };
    }

    /** A route's parts: [0] is "" (before the first slash), or the whole of nothing for {@code /v1/projects}. */
    private static String[] parts(String path) { return path.substring("/v1/projects".length()).split("/", -1); }

    /**
     * Answers a request to one of these routes.
     *
     * @param caller who calls: a key it makes has no scope beyond its own, nor, if it holds a per-user key, a later
     *               expiry
     */
    public Reply handle(String method, String path, Map<String, List<String>> query, byte[] body, Principal caller) {
        String[] parts = parts(path);
        String allow = allowed(path);
        if (parts.length == 1) return method.equals("GET") ? projects() : notAllowed(allow);
        String project = parts[1];
        if (!project.equals(store.projectId())) return notFound("no such project");
        if (parts.length == 2) return method.equals("GET") ? project() : notAllowed(allow);
        if (parts[2].equals("usage") && usage != null) {
            if (parts.length != 4 || !parts[3].equals("breakdown")) return notFound("no such route");
            return method.equals("GET") ? breakdown(query) : notAllowed(allow);
        }
        if (!parts[2].equals("keys")) return notFound("no such route");
        if (parts.length == 3) {
            return switch (method) {
                case "GET" -> list(query);
                case "POST" -> create(body, caller);
                default -> notAllowed(allow);
            };
        }
        if (parts.length != 4 || parts[3].isEmpty()) return notFound("no such route");
        String id = parts[3];
        return switch (method) {
            case "GET" -> store.get(id).map(k -> {
                ObjectNode out = Reply.JSON.createObjectNode();
                // As Deepgram's reference has it: the key inside the member.
                member(out.putObject("item").putObject("member")).set("api_key", describe(k));
                return Reply.ok(out);
            }).orElseGet(() -> notFound("no such key"));
            case "DELETE" -> {
                try {
                    if (!store.revoke(id, caller.keyId())) yield notFound("no such key");
                } catch (KeyStore.Revoked e) {
                    yield revoked();
                }
                stopped.accept(store.refresh());
                ObjectNode out = Reply.JSON.createObjectNode();
                out.put("message", "Successfully deleted the key");
                yield Reply.ok(out);
            }
            default -> notAllowed(allow);
        };
    }

    /**
     * {@code GET /v1/projects}: Mauna's one project. Deepgram answers it for any valid key, and clients check a key
     * that way, so it is the one route here that needs no admin scope: a listen or speak key gets it too.
     */
    public Reply projects() {
        ObjectNode out = Reply.JSON.createObjectNode();
        out.putArray("projects").add(projectNode());
        return Reply.ok(out);
    }

    private Reply project() { return Reply.ok(projectNode()); }

    private ObjectNode projectNode() {
        ObjectNode p = Reply.JSON.createObjectNode();
        p.put("project_id", store.projectId());
        p.put("name", "Mauna");
        return p;
    }

    private Reply list(Map<String, List<String>> query) {
        String status = first(query, "status");
        if (status != null && !status.equals("active") && !status.equals("expired"))
            return Reply.badRequest("status must be active or expired");
        Instant now = Instant.now();
        ObjectNode out = Reply.JSON.createObjectNode();
        ArrayNode keys = out.putArray("api_keys");
        for (ApiKey k : store.list()) {
            if (status != null && k.live(now) != status.equals("active")) continue;
            ObjectNode item = keys.addObject();
            member(item.putObject("member"));
            item.set("api_key", describe(k));
        }
        return Reply.ok(out);
    }

    private Reply create(byte[] body, Principal caller) {
        JsonNode json;
        try {
            json = Reply.JSON.readTree(body);
        } catch (RuntimeException e) {
            return Reply.badRequest(
                    "the body must be JSON, such as {\"comment\": \"kiosk\", \"scopes\": [\"member\"]}");
        }
        if (json == null || !json.isObject()) return Reply.badRequest("the body must be a JSON object");
        JsonNode c = json.path("comment");
        if (!c.isString() || c.asString().isBlank())
            return Reply.badRequest("comment is required: what the key is for");
        String comment = c.asString().strip();
        if (comment.length() > MAX_COMMENT)
            return Reply.badRequest("comment is at most " + MAX_COMMENT + " characters");
        Set<Scope> scopes;
        try {
            scopes = scopes(json.path("scopes"));
        } catch (IllegalArgumentException e) {
            return Reply.badRequest(e.getMessage());
        }
        if (!caller.scopes().containsAll(scopes))
            return Reply.error(403, "INSUFFICIENT_PERMISSIONS", "a key can't make a key with scopes it lacks");
        List<String> tags = new ArrayList<>();
        JsonNode t = json.path("tags");
        if (!t.isMissingNode() && !t.isNull()) {
            if (!t.isArray() || t.size() > MAX_TAGS) return Reply.badRequest("tags is a list of at most " + MAX_TAGS);
            for (JsonNode tag : t) {
                if (!tag.isString() || tag.asString().isBlank() || tag.asString().length() > MAX_TAG)
                    return Reply.badRequest("each tag is a string of 1 to " + MAX_TAG + " characters");
                tags.add(tag.asString());
            }
        }
        Instant expires;
        try {
            expires = expiry(json.path("expiration_date"), json.path("time_to_live_in_seconds"));
        } catch (IllegalArgumentException e) {
            return Reply.badRequest(e.getMessage());
        }
        KeyStore.Created made;
        try {
            made = store.create(comment, scopes, tags, expires, caller.keyId());
        } catch (IllegalArgumentException e) {
            return Reply.badRequest(e.getMessage());
        } catch (KeyStore.Revoked e) {
            return revoked();
        }
        ObjectNode out = describe(made.key());
        out.put("key", made.secret());
        return Reply.ok(out);
    }

    /**
     * Scopes as named: Mauna's own ({@code listen}, {@code speak}, {@code admin}), or Deepgram's roles, which mean the
     * voice ({@code member}) or the voice and managing keys ({@code admin}, {@code owner}).
     */
    static Set<Scope> scopes(JsonNode given) {
        if (!given.isArray() || given.isEmpty())
            throw new IllegalArgumentException("scopes is a list: listen, speak, admin, or Deepgram's member");
        Set<Scope> out = EnumSet.noneOf(Scope.class);
        for (JsonNode s : given) {
            String name = s.isString() ? s.asString().strip().toLowerCase(Locale.ROOT) : "";
            switch (name) {
                case "listen" -> out.add(Scope.LISTEN);
                case "speak" -> out.add(Scope.SPEAK);
                case "member" -> out.addAll(EnumSet.of(Scope.LISTEN, Scope.SPEAK));
                case "admin", "owner" -> out.addAll(EnumSet.of(Scope.LISTEN, Scope.SPEAK, Scope.ADMIN));
                default -> throw new IllegalArgumentException("unknown scope \"" + (s.isString() ? s.asString() : s)
                        + "\": use listen, speak, admin, or Deepgram's member");
            }
        }
        return out;
    }

    /** When a key made now expires: an ISO date or instant, or a time to live; not both. Null for never. */
    static Instant expiry(JsonNode date, JsonNode ttl) {
        boolean hasDate = !date.isMissingNode() && !date.isNull(), hasTtl = !ttl.isMissingNode() && !ttl.isNull();
        if (hasDate && hasTtl)
            throw new IllegalArgumentException("give expiration_date or time_to_live_in_seconds, not both");
        if (hasTtl) {
            if (!ttl.isNumber() || !(ttl.asDouble() >= 1) || ttl.asDouble() > Duration.ofDays(3650).toSeconds())
                throw new IllegalArgumentException("time_to_live_in_seconds must be a number of seconds, from 1 to "
                        + Duration.ofDays(3650).toSeconds() + " (ten years)");
            return Instant.now().plusMillis(Math.round(ttl.asDouble() * 1000));
        }
        if (!hasDate) return null;
        if (!date.isString()) throw new IllegalArgumentException("expiration_date must be an ISO-8601 date or time");
        String d = date.asString().strip();
        try {
            return Instant.parse(d);
        } catch (DateTimeParseException notInstant) {
            try {
                return java.time.OffsetDateTime.parse(d).toInstant();
            } catch (DateTimeParseException notOffset) {
                try {
                    return LocalDate.parse(d).atStartOfDay(ZoneOffset.UTC).toInstant();
                } catch (DateTimeParseException notDate) {
                    throw new IllegalArgumentException("expiration_date must be an ISO-8601 date or time, not \"" + d
                            + "\"");
                }
            }
        }
    }

    /** A key as Deepgram describes one: never its secret, which no one has after it is made. */
    static ObjectNode describe(ApiKey k) {
        ObjectNode o = Reply.JSON.createObjectNode();
        o.put("api_key_id", k.id());
        o.put("comment", k.comment());
        ArrayNode scopes = o.putArray("scopes");
        k.scopes().stream().map(s -> s.name().toLowerCase(Locale.ROOT)).sorted().forEach(scopes::add);
        ArrayNode tags = o.putArray("tags");
        k.tags().forEach(tags::add);
        if (k.expires() != null) o.put("expiration_date", k.expires().toString());
        o.put("created", k.created().toString());
        return o;
    }

    /** Mauna has no members: every key is the operator's. */
    private static ObjectNode member(ObjectNode m) {
        m.put("member_id", "operator");
        m.put("email", "");
        return m;
    }

    private static Reply notFound(String why) { return Reply.error(404, "NOT_FOUND", why); }

    /** The caller's key was revoked or expired since it was checked: answered as a bad key is, before the check. */
    private static Reply revoked() { return Reply.error(401, "INVALID_AUTH", "Invalid credentials."); }

    /** A 405, as Mauna's other routes answer one; the caller adds the {@code Allow} header ({@link #allowed}). */
    private static Reply notAllowed(String allowed) {
        return Reply.error(405, "Method Not Allowed", "use " + allowed.replace(", ", " or "));
    }

    /**
     * {@code GET .../usage/breakdown}, as Deepgram's: {@code start} and {@code end} days (UTC, both included; by
     * default the 30 days to today), {@code grouping} by {@code accessor} or {@code endpoint}, and filters
     * {@code accessor} and {@code endpoint}. Mauna counts requests, hours of audio heard and characters spoken; the
     * other filters Deepgram takes describe features Mauna doesn't meter, so they are refused rather than ignored.
     */
    private Reply breakdown(Map<String, List<String>> query) {
        for (String name : query.keySet())
            if (!Set.of("start", "end", "grouping", "accessor", "endpoint").contains(name))
                return Reply.badRequest("Mauna's usage takes start, end, grouping, accessor and endpoint, not " + name);
        LocalDate end, start;
        try {
            String e = first(query, "end"), s = first(query, "start");
            end = e == null ? LocalDate.now(ZoneOffset.UTC) : LocalDate.parse(e);
            start = s == null ? end.minusDays(29) : LocalDate.parse(s);
        } catch (DateTimeException e) {   // unparsed, or a default start before the first day there is
            return Reply.badRequest("start and end are days, such as 2026-12-10");
        }
        if (start.isAfter(end)) return Reply.badRequest("start is after end");
        if (ChronoUnit.DAYS.between(start, end) >= Usage.KEEP_DAYS)
            return Reply.badRequest("a report covers at most " + Usage.KEEP_DAYS + " days: what Mauna keeps");
        String grouping = first(query, "grouping");
        if (grouping != null && !grouping.equals("accessor") && !grouping.equals("endpoint"))
            return Reply.badRequest("Mauna groups usage by accessor or endpoint");
        String endpoint = first(query, "endpoint");
        if (endpoint != null && !endpoint.equals("listen") && !endpoint.equals("speak"))
            return Reply.badRequest("endpoint is listen or speak");
        return Reply.ok(usage.breakdown(start, end, grouping, first(query, "accessor"), endpoint));
    }

    private static String first(Map<String, List<String>> query, String name) {
        return Optional.ofNullable(query.get(name)).filter(v -> !v.isEmpty()).map(v -> v.get(0)).orElse(null);
    }
}
