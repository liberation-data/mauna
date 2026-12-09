///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 22+
//DEPS org.fornax4j:fornax-tts:0.3.10
//DEPS org.fornax4j:fornax-natives-${natives:linux-x86_64-vulkan}:0.3.10
//RUNTIME_OPTIONS --enable-native-access=ALL-UNNAMED
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.tts.TtsModel;

/**
 * Makes the bench's speech: the same texts, voices and seed each time, spoken by Kokoro through Fornax4j, so every
 * run of the bench hears the same audio. bench/run.sh derives the long and noisy clips from these.
 *
 *   jbang bench/MakeClips.java <dir>          (-Dnatives=macos-aarch64-metal on a Mac)
 */
public class MakeClips {

    record Clip(String name, String voice, String lang, String text) {}

    static final List<Clip> CLIPS = List.of(
            new Clip("en-sentence", "af_heart", "en-us", "Could you turn the kitchen lights down a little, please?"),
            new Clip("en-paragraph", "af_heart", "en-us",
                    "I used to think the hard part of building something was getting it to work. It isn't. The hard "
                    + "part comes later, around two in the morning, when it works perfectly and you still don't know "
                    + "why. So you take it apart again, piece by piece, and there it is: one small mistake, quietly "
                    + "holding everything up. Do you fix it? Of course you do."),
            new Clip("es-paragraph", "ef_dora", "es",
                    "El tren de las ocho salió con veinte minutos de retraso, y nadie en el andén pareció sorprenderse. "
                    + "Una mujer sacó un libro, un niño contó las palomas, y el revisor, sin prisa, repitió el mismo "
                    + "aviso tres veces."),
            new Clip("fr-paragraph", "ff_siwis", "fr-fr",
                    "Le marché ouvre à sept heures, mais les meilleurs fruits partent avant huit. Il faut arriver tôt, "
                    + "choisir sans hésiter, et ne jamais demander le prix des cerises en juin."),
            new Clip("it-paragraph", "if_sara", "it",
                    "La biblioteca chiude alle sei, ma il custode lascia sempre accesa una lampada vicino alla finestra, "
                    + "per chi dimentica qualcosa e torna di corsa."));

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args.length > 0 ? args[0] : "bench/clips");
        Files.createDirectories(dir);
        try (TtsModel kokoro = new TtsModel("kokoro")) {
            for (Clip c : CLIPS) {
                if (!kokoro.voices().contains(c.voice()))
                    throw new IllegalStateException("no voice " + c.voice() + "; Kokoro has " + kokoro.voices());
                Audio a = kokoro.speak(c.text(), c.voice(), TtsModel.Options.DEFAULT.withSeed(1).withLang(c.lang()), null);
                a.writeWav(dir.resolve(c.name() + ".wav").toFile());
                System.out.printf("%s: %.1f s%n", c.name(), a.seconds());
            }
        }
    }
}
