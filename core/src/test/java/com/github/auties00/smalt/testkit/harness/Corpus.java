package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes the files of {@linkplain Recipe recipes} and keeps them under a name that is the hash of the recipe, of those
 * of its inputs, and of the version of the tool (of Smalt's classes and
 * of the class the code is in, for a file that Java code makes), so that a file is never older than
 * what makes it.
 *
 * <p>The files live in {@code target/harness-corpus} at the root of the repository, where every module shares them, or
 * in the directory the {@code smalt.harness.corpus} property names. They are read-only: a check that edits a file edits
 * a copy.
 */
public final class Corpus {
    private static final Duration TIMEOUT = Duration.ofMinutes(10);

    private static final Map<Recipe, Path> FILES = new ConcurrentHashMap<>();

    private static final Map<Oracle.Tool, String> VERSIONS = new ConcurrentHashMap<>();

    private static String smalt;

    private Corpus() {
        throw new AssertionError();
    }

    /**
     * Returns the file of a recipe, making it and its inputs on first use. The calling test is skipped when the tool
     * that makes the file is not installed, and fails when making it fails.
     *
     * @param recipe the recipe
     * @return the file, which must not be changed
     */
    public static Path file(Recipe recipe) throws Exception {
        var known = FILES.get(recipe);
        if (known != null) {
            return known;
        }
        var file = make(recipe);
        FILES.put(recipe, file);
        return file;
    }

    private static Path make(Recipe recipe) throws Exception {
        if (recipe instanceof Recipe.Hosted hosted) {
            return hosted(hosted);
        }
        var inputs = new ArrayList<Path>();
        for (var input : recipe.inputs()) {
            inputs.add(file(input));
        }
        var directory = Files.createDirectories(directory());
        var target = directory.resolve(hash(identity(recipe)) + "." + recipe.extension());
        if (Files.isRegularFile(target)) {
            return target;
        }
        var temporary = Files.createTempFile(directory, "making-", "." + recipe.extension());
        try {
            switch (recipe) {
                case Recipe.Command command -> {
                    var arguments = new ArrayList<String>();
                    for (var argument : command.arguments) {
                        argument = argument.replace("{out}", temporary.toString());
                        for (var i = 0; i < inputs.size(); i++) {
                            argument = argument.replace("{" + i + "}", inputs.get(i).toString());
                        }
                        arguments.add(argument);
                    }
                    Oracle.run(command.tool, TIMEOUT, arguments);
                }
                case Recipe.Code code -> code.maker.make(List.copyOf(inputs), temporary);
                case Recipe.Hosted ignored -> throw new AssertionError();
            }
            if (Files.size(temporary) == 0) {
                throw new IllegalStateException("an empty file from " + recipe);
            }
            // on the disk before it gets its name: after a power failure a named file would otherwise lack its contents
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            return Scratch.place(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Path hosted(Recipe.Hosted hosted) throws IOException {
        return hosted.member == null ? Conformance.vector(hosted.name)
                : Conformance.archive(hosted.name).member(hosted.member);
    }

    private static Path directory() {
        var configured = System.getProperty("smalt.harness.corpus", "");
        return configured.isBlank() ? Differences.repositoryRoot().resolve("target").resolve("harness-corpus")
                : Path.of(configured).toAbsolutePath();
    }

    /** Returns the text whose hash names the file of a recipe. */
    private static String identity(Recipe recipe) throws IOException {
        var text = new StringBuilder(recipe.key()).append('\n').append(recipe.extension()).append('\n');
        switch (recipe) {
            case Recipe.Command command -> text.append(version(command.tool));
            case Recipe.Code code -> text.append(smalt()).append(host(code.maker));
            // new contents under an old name give new files
            case Recipe.Hosted hosted -> text.append(Conformance.sha256(hosted(hosted)));
        }
        for (var input : recipe.inputs()) {
            text.append('\n').append(hash(identity(input)));
        }
        return text.toString();
    }

    /** Returns a hash of the class a maker is written in, so that a change of the maker makes the file again. */
    private static String host(Recipe.Maker maker) throws IOException {
        var name = maker.getClass().getName().replaceFirst("\\$\\$Lambda.*", "");
        try (var bytes = maker.getClass().getClassLoader().getResourceAsStream(name.replace('.', '/') + ".class")) {
            if (bytes == null) {
                throw new IllegalStateException("no class file of " + name);
            }
            return HexFormat.of().formatHex(sha256().digest(bytes.readAllBytes()));
        }
    }

    private static String version(Oracle.Tool tool) throws IOException {
        var known = VERSIONS.get(tool);
        if (known == null) {
            var option = switch (tool) {
                case FFMPEG, FFPROBE -> "-version";
                case EXIFTOOL -> "-ver";
                default -> "--version";
            };
            // some tools print their version on standard error or exit with an error after it
            var result = Oracle.execute(tool, Duration.ofMinutes(1), null, List.of(option));
            known = new String(result.stdout(), StandardCharsets.UTF_8) + result.stderr();
            VERSIONS.put(tool, known);
        }
        return known;
    }

    /** Returns a hash of the main classes of Smalt on the class path, in jars or class directories. */
    private static synchronized String smalt() throws IOException {
        if (smalt == null) {
            var digest = sha256();
            var paths = System.getProperty("java.class.path", "") + java.io.File.pathSeparator
                    + System.getProperty("jdk.module.path", "");
            for (var entry : paths.split(java.io.File.pathSeparator)) {
                var path = Path.of(entry);
                var name = path.getFileName() == null ? "" : path.getFileName().toString();
                if (name.startsWith("smalt-") && name.endsWith(".jar")) {
                    digest.update(Files.readAllBytes(path));
                } else if (name.equals("classes") && Files.isDirectory(path)) {
                    try (var files = Files.walk(path)) {
                        for (var file : files.filter(Files::isRegularFile).sorted().toList()) {
                            digest.update(path.relativize(file).toString().getBytes(StandardCharsets.UTF_8));
                            digest.update(Files.readAllBytes(file));
                        }
                    }
                }
            }
            smalt = HexFormat.of().formatHex(digest.digest());
        }
        return smalt;
    }

    private static String hash(String text) {
        return HexFormat.of().formatHex(sha256().digest(text.getBytes(StandardCharsets.UTF_8)), 0, 12);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
