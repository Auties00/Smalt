package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.container.packaging.Packager;
import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.container.packaging.Rendition;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A presentation to package and play.
 *
 * @param format the manifest and the segments, for example {@code hls/ts}
 * @param name what is special about it
 * @param parts the renditions
 * @param options how Smalt packages them
 * @param outside how another packager packages the same files, or {@code null} where none can
 * @param settings what the players need to know: {@code language}, {@code subtitles}, {@code change} of the
 * quality on the way, {@code encrypted} pictures, the one {@code player} it is for, {@code config.hls}, {@code
 * config.shaka}
 */
record Show(String format, String name, List<Part> parts, PackagingOptions options, Outside outside,
            Map<String, Object> settings) {
    /**
     * A rendition.
     *
     * @param kind its kind
     * @param name its name
     * @param language its language, or {@code null}
     * @param file its file
     */
    record Part(Rendition.Kind kind, String name, String language, Recipe file) {
        static Part variant(Recipe file) {
            return new Part(Rendition.Kind.VARIANT, "v", null, file);
        }

        static Part variant(String name, Recipe file) {
            return new Part(Rendition.Kind.VARIANT, name, null, file);
        }

        static Part sound(String language, Recipe file) {
            return new Part(Rendition.Kind.AUDIO, "a-" + language, language, file);
        }

        static Part subtitles(String language, Recipe file) {
            return new Part(Rendition.Kind.SUBTITLES, "s-" + language, language, file);
        }

        /** {@return whether the file holds pictures, by its name} */
        boolean pictures() {
            return kind == Rendition.Kind.VARIANT && !name.startsWith("sound");
        }
    }

    /** Another packager. */
    @FunctionalInterface
    interface Outside {
        /**
         * Packages files.
         *
         * @param files the files of the parts, in order
         * @param directory the empty directory to write to; the manifest is called as Smalt's
         */
        void pack(List<Path> files, Path directory) throws Exception;
    }

    boolean dash() {
        return format.startsWith("dash");
    }

    /** {@return the file a player opens} */
    String manifest() {
        return dash() ? options.manifestName() : options.masterPlaylistName();
    }

    /** {@return whether there are pictures to see} */
    boolean pictures() {
        return parts.stream().anyMatch(Part::pictures);
    }

    /** {@return the language of the sound to play, English where there is one sound} */
    String language() {
        return settings.getOrDefault("language", "en").toString();
    }

    /** {@return the options of a player's {@code load} function} */
    Map<String, Object> load(Player player, String address) {
        var load = new java.util.TreeMap<String, Object>();
        load.put("url", address + manifest());
        load.put("sound", true);
        for (var key : List.of("language", "subtitles", "change")) {
            if (settings.containsKey(key)) {
                load.put(key, settings.get(key));
            }
        }
        if (player == Player.HLS && settings.containsKey("encrypted")) {
            load.put("config", Shows.licensed(address));
        } else if (settings.get("config." + player.id()) instanceof Map<?, ?> config) {
            load.put("config", config);
        }
        return load;
    }

    /** Opens the renditions and passes them on. */
    void open(RenditionsUser user) throws Exception {
        var sources = new ArrayList<MediaSource>();
        try {
            var renditions = new ArrayList<Rendition>();
            for (var part : parts) {
                var source = MediaSource.of(Corpus.file(part.file()));
                sources.add(source);
                var rendition = Rendition.builder(source).kind(part.kind()).name(part.name());
                if (part.language() != null) {
                    rendition.language(part.language()).label("Label " + part.language());
                    if (part.kind() == Rendition.Kind.AUDIO && part.language().equals("en")) {
                        rendition.defaultRendition(true);
                    }
                }
                renditions.add(rendition.build());
            }
            user.use(renditions);
        } finally {
            for (var source : sources) {
                source.close();
            }
        }
    }

    /** What uses the open renditions. */
    @FunctionalInterface
    interface RenditionsUser {
        void use(List<Rendition> renditions) throws Exception;
    }

    /** Packages the presentation with Smalt. */
    Published smalt() throws Exception {
        var published = new Published();
        open(renditions -> Packager.pack(renditions, published, options));
        return published;
    }

    /** Packages the presentation with the other packager. */
    Published reference(Path directory) throws Exception {
        var files = new ArrayList<Path>();
        for (var part : parts) {
            files.add(Corpus.file(part.file()));
        }
        outside.pack(files, directory);
        return Published.of(directory);
    }
}
