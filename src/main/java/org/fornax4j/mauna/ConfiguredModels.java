package org.fornax4j.mauna;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;

/**
 * The models {@code mauna} downloads before it starts its Fornax4j server ({@link EmbeddedServer}): the one it listens
 * with, {@code MAUNA_LISTEN_MODEL}, and the one it speaks with, {@code MAUNA_SPEAK_MODEL}, and nothing else. The
 * server itself downloads nothing a request names, as a {@code fornax server} doesn't, since its API is open to every
 * program on this machine; so Mauna fetches its own, once, as {@code fornax pull} would.
 *
 * <p>Only a setting that is a Fornax4j catalogue alias ({@code whisper-base.en}, {@code kokoro}) is downloaded, and
 * only when it isn't on disk already (the Hugging Face cache, or a folder in {@code FORNAX_MODEL_DIRS}). Any other
 * value (a path, a model folder, a Hugging Face reference) is used as it is: it must be on disk already, as for a
 * {@code fornax server}, or requests for it are refused; unless it is preloaded ({@link EmbeddedSetup#preload}), when
 * the server downloads a Hugging Face reference as it starts, as {@code fornax server -m} does. With neither set, Mauna
 * uses a model of each kind that is on disk already, as it always has, and nothing is downloaded. The hub is Fornax4j's own ({@link FornaxHub#standard()}),
 * so it reads {@code HF_HUB_OFFLINE}, {@code HF_TOKEN}, {@code HF_ENDPOINT} and the cache's variables as
 * {@code fornax pull} does.
 *
 * <p>Apart from {@link MaunaPlugin}: it uses Fornax4j's hub, which a server's plugin can't see, so only the
 * {@code mauna} command loads it.
 */
final class ConfiguredModels {

    private static final System.Logger LOG = System.getLogger(ConfiguredModels.class.getName());

    private ConfiguredModels() {}

    /** Where models are found and downloaded: {@link FornaxHub}, but for tests. */
    interface Hub {
        /** Whether every file of {@code set} is on disk. */
        boolean has(ModelSet set);

        /** Downloads what {@code set} is missing, as {@link FornaxHub#pull} does. */
        void pull(ModelSet set) throws IOException;

        /** Fornax4j's usual hub, as {@code fornax pull} uses it, logging each download's progress. */
        static Hub standard() {
            FornaxHub hub = FornaxHub.standard();
            return new Hub() {
                @Override public boolean has(ModelSet set) { return hub.status(set).available(); }
                @Override public void pull(ModelSet set) throws IOException { hub.pull(set, PullListener.logging()); }
            };
        }
    }

    /**
     * Downloads the catalogue models {@code setup}'s settings name for Mauna to listen and speak with that aren't on
     * disk yet, each once. {@code hub} is asked for only when there is one to look for.
     *
     * @throws Main.Refused for a download that fails, naming the setting, the model and the hub's reason: status 1
     *                      for one worth trying again as it is (the network, the Hub's rate limit), 2 for one the
     *                      operator must fix (offline, a gated repo, too little disk, a Hub address that can't be used)
     */
    static void pull(EmbeddedSetup setup, Supplier<Hub> hub) throws Main.Refused {
        Map<String, ModelSet> wanted = wanted(setup.settings());
        if (wanted.isEmpty()) return;
        Hub h = hub.get();
        for (Map.Entry<String, ModelSet> e : wanted.entrySet()) {
            ModelSet set = e.getValue();
            if (h.has(set)) continue;
            LOG.log(System.Logger.Level.INFO, "Downloading {0} ({1}), {2}, before Mauna starts", set.id(),
                    set.title(), e.getKey());
            try {
                h.pull(set);
            } catch (HubException x) {
                throw refused(x.reason() == HubException.Reason.RATE_LIMITED ? 1 : 2, e.getKey(), set, x);
            } catch (IOException x) {
                throw refused(1, e.getKey(), set, x);
            } catch (IllegalArgumentException x) {   // an HF_ENDPOINT the hub can't use
                throw refused(2, e.getKey(), set, x);
            }
            LOG.log(System.Logger.Level.INFO, "Downloaded {0}", set.id());
        }
    }

    /**
     * The catalogue sets Mauna's settings name, by the setting that names it first: one named twice is downloaded once.
     * A set of a kind the setting can't use (a chat model to listen with) is left out and said in the log, as Mauna
     * would refuse it anyway, so downloading it would only fill the disk.
     */
    static Map<String, ModelSet> wanted(Map<String, String> settings) {
        Map<String, ModelSet> wanted = new LinkedHashMap<>();
        want(wanted, settings, "MAUNA_LISTEN_MODEL", ModelSet.Kind.TRANSCRIPTION);
        want(wanted, settings, "MAUNA_SPEAK_MODEL", ModelSet.Kind.SPEECH);
        return wanted;
    }

    private static void want(Map<String, ModelSet> wanted, Map<String, String> settings, String name,
            ModelSet.Kind kind) {
        String id = settings.get(name);
        if (id == null || id.isBlank()) return;
        Optional<ModelSet> set = ModelCatalog.byName(id.strip());
        if (set.isEmpty()) return;   // not an alias: on disk already, or refused when asked for, as by a fornax server
        if (set.get().kind() != kind) {
            LOG.log(System.Logger.Level.WARNING, "{0} is {1}, {2}, which Mauna can''t use there: not downloaded", name,
                    set.get().id(), set.get().kind().aNoun());
            return;
        }
        if (!wanted.containsValue(set.get())) wanted.put(name, set.get());
    }

    /**
     * {@code id}, unless it is a catalogue alias of a kind other than {@code kind} (a chat model to listen with), which
     * Mauna can't use there: then null, so that it is neither downloaded nor loaded only to be refused.
     */
    static String usable(String id, ModelSet.Kind kind) {
        if (id == null) return null;
        return ModelCatalog.byName(id.strip()).map(ModelSet::kind).filter(k -> k != kind).isPresent() ? null : id;
    }

    private static Main.Refused refused(int status, String setting, ModelSet set, Exception e) {
        String why = Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName()).strip()
                .replaceAll("\\s*\\R\\s*", " ");
        return new Main.Refused(status, "couldn't download " + set.id() + " (" + setting + "): " + why);
    }
}
