package org.liberationdata.mauna.keys;

import java.io.PrintStream;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.liberationdata.mauna.auth.Scope;
import org.liberationdata.mauna.http.Reply;

/**
 * {@code mauna keys}: make, list and revoke per-user keys, for an operator without HTTP tools. It works on the key file
 * itself, so it needs no running Mauna and no master key; a running Mauna picks the change up within a second.
 */
public final class KeysCommand {

    private static final String USAGE = """
            usage: mauna keys create --scope listen,speak[,admin] --comment TEXT \
            [--expires-in 30d|12h|90m|60s] [--tag T]...
                   mauna keys list
                   mauna keys revoke KEY_ID
            Keys live in Mauna's data folder (MAUNA_DATA_DIR). A key's secret is shown once, when it is made.""";

    /** The longest a key may live: ten years, as the key routes allow. */
    private static final Duration MAX_EXPIRY = Duration.ofDays(3650);

    private KeysCommand() {}

    /**
     * Runs one command on the store in {@code dataDir}.
     *
     * @return the exit status: 0 done, 1 not done (no such key, or a data folder it can't
     *         write), 2 a usage mistake or a key file it can't read
     */
    public static int run(List<String> args, java.nio.file.Path dataDir, PrintStream out, PrintStream err) {
        if (args.isEmpty() || args.get(0).equals("help") || args.get(0).equals("--help")) {
            (args.isEmpty() ? err : out).println(USAGE);
            return args.isEmpty() ? 2 : 0;
        }
        if (dataDir == null) {
            err.println("mauna keys: no data folder: set MAUNA_DATA_DIR");
            return 2;
        }
        KeyStore store;
        try {
            store = new KeyStore(dataDir, InstantSource.system());
        } catch (IllegalStateException e) {
            err.println("mauna keys: " + e.getMessage());
            return 2;
        }
        try {
            return switch (args.get(0)) {
                case "create" -> create(args.subList(1, args.size()), store, out);
                case "list" -> list(args.subList(1, args.size()), store, out);
                case "revoke" -> revoke(args.subList(1, args.size()), store, out, err);
                default -> throw new IllegalArgumentException("unknown command " + args.get(0));
            };
        } catch (IllegalArgumentException e) {
            err.println("mauna keys: " + e.getMessage());
            err.println(USAGE);
            return 2;
        } catch (java.io.UncheckedIOException | IllegalStateException e) {
            // A data folder it can't write, or a key file gone bad: the operator's to fix, told in a line.
            err.println("mauna keys: " + e.getMessage());
            return 1;
        }
    }

    private static int create(List<String> args, KeyStore store, PrintStream out) {
        Set<Scope> scopes = EnumSet.noneOf(Scope.class);
        String comment = null;
        Instant expires = null;
        List<String> tags = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String flag = args.get(i);
            if (i + 1 >= args.size()) throw new IllegalArgumentException(flag + " needs a value");
            String value = args.get(++i);
            switch (flag) {
                case "--scope" -> {
                    var names = Reply.JSON.createArrayNode();
                    for (String s : value.split(",")) names.add(s);
                    scopes.addAll(KeyRoutes.scopes(names));
                }
                case "--comment" -> comment = value;
                case "--expires-in" -> expires = Instant.now().plus(duration(value));
                case "--tag" -> tags.add(value);
                default -> throw new IllegalArgumentException("unknown option " + flag);
            }
        }
        if (scopes.isEmpty()) throw new IllegalArgumentException("--scope is required");
        if (comment == null || comment.isBlank()) throw new IllegalArgumentException("--comment is required");
        KeyStore.Created made = store.create(comment.strip(), scopes, tags, expires);
        out.println("id:     " + made.key().id());
        out.println("scopes: " + names(made.key().scopes()));
        if (expires != null) out.println("expires: " + expires);
        out.println("key:    " + made.secret());
        out.println("The key is shown this once: store it now. Clients send it as Authorization: Token <key>.");
        return 0;
    }

    private static int list(List<String> args, KeyStore store, PrintStream out) {
        if (!args.isEmpty()) throw new IllegalArgumentException("list takes no arguments");
        Instant now = Instant.now();
        List<ApiKey> keys = store.list();
        if (keys.isEmpty()) out.println("no keys");
        for (ApiKey k : keys) {
            String state = k.expires() == null ? "" : (k.live(now) ? "  expires " : "  EXPIRED ") + k.expires();
            out.println(k.id() + "  " + names(k.scopes()) + "  " + k.comment() + state);
        }
        return 0;
    }

    private static int revoke(List<String> args, KeyStore store, PrintStream out, PrintStream err) {
        if (args.size() != 1) throw new IllegalArgumentException("revoke takes one key id");
        if (!store.revoke(args.get(0))) {
            err.println("mauna keys: no key " + args.get(0));
            return 1;
        }
        out.println("revoked " + args.get(0));
        return 0;
    }

    /** {@code 30d}, {@code 12h}, {@code 90m} or {@code 60s}. */
    static Duration duration(String text) {
        String t = text.strip().toLowerCase(Locale.ROOT);
        if (t.length() < 2) throw new IllegalArgumentException("--expires-in is like 30d, 12h, 90m or 60s");
        long n;
        try {
            n = Long.parseLong(t.substring(0, t.length() - 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--expires-in is like 30d, 12h, 90m or 60s, not " + text);
        }
        if (n < 1) throw new IllegalArgumentException("--expires-in must be positive");
        // Capped as the key routes cap a time to live; the cap on n first keeps the units' arithmetic from overflowing.
        if (n > MAX_EXPIRY.toSeconds()) throw new IllegalArgumentException("--expires-in is at most 3650d");
        Duration d = switch (t.charAt(t.length() - 1)) {
            case 'd' -> Duration.ofDays(n);
            case 'h' -> Duration.ofHours(n);
            case 'm' -> Duration.ofMinutes(n);
            case 's' -> Duration.ofSeconds(n);
            default -> throw new IllegalArgumentException("--expires-in is like 30d, 12h, 90m or 60s, not " + text);
        };
        if (d.compareTo(MAX_EXPIRY) > 0) throw new IllegalArgumentException("--expires-in is at most 3650d");
        return d;
    }

    private static String names(Set<Scope> scopes) {
        return scopes.stream().map(s -> s.name().toLowerCase(Locale.ROOT)).sorted().collect(Collectors.joining(","));
    }
}
