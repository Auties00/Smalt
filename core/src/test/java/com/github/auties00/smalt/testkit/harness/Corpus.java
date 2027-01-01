package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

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

    private static final String PACKAGE = "com/github/auties00/smalt/";

    private static final String SERVICES = "META-INF/services/com.github.auties00.smalt.";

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

    /**
     * Returns a hash of the main classes of Smalt on the class path, in jars or class directories of any name.
     *
     * @throws IllegalStateException if a class of Smalt that runs is in none of them: files made by other classes would be used
     */
    private static synchronized String smalt() throws IOException {
        if (smalt == null) {
            var digest = sha256();
            var entries = new ArrayList<Path>();
            for (var entry : (System.getProperty("java.class.path", "") + java.io.File.pathSeparator
                    + System.getProperty("jdk.module.path", "")).split(java.io.File.pathSeparator)) {
                if (!entry.isBlank() && Files.exists(Path.of(entry))) {
                    entries.add(Path.of(entry));
                }
            }
            // a folder with tests counts for the main classes that lie in it as well, as they replace those of Smalt
            var names = new TreeSet<String>();
            var folders = new HashMap<Path, List<Path>>();
            for (var path : entries) {
                if (changes(path)) {
                    try (var files = Files.walk(path)) {
                        folders.put(path, files.filter(Files::isRegularFile).sorted().toList());
                    }
                    if (!tests(path)) {
                        folders.get(path).forEach(file -> names.add(name(path, file)));
                    }
                }
            }
            var hashed = new HashSet<Path>();
            for (var path : entries) {
                if (jar(path)) {
                    digest.update(Files.readAllBytes(path));
                    hashed.add(path.toAbsolutePath().normalize());
                    try (var jar = new JarFile(path.toFile())) {
                        jar.stream().map(ZipEntry::getName).filter(name -> !name.endsWith("/")).forEach(names::add);
                    }
                } else if (folders.containsKey(path)) {
                    for (var file : folders.get(path)) {
                        if (names.contains(name(path, file)) && (!tests(path) || name(path, file).startsWith(PACKAGE)
                                || name(path, file).startsWith(SERVICES))) {
                            digest.update(path.relativize(file).toString().getBytes(StandardCharsets.UTF_8));
                            digest.update(Files.readAllBytes(file));
                            hashed.add(file.toAbsolutePath().normalize());
                        }
                    }
                }
            }
            for (var name : names) {
                if (name.startsWith(PACKAGE) && name.endsWith(".class")) {
                    var used = Corpus.class.getClassLoader().getResource(name);
                    if (used == null || !hashed.contains(Path.of(URI.create(used.getProtocol().equals("jar")
                            ? used.getPath().replaceFirst("!/.*", "") : used.toString())).normalize())) {
                        throw new IllegalStateException("the class " + name + " is used from " + used
                                + ", which is not in the hash of the files that Smalt makes");
                    }
                }
            }
            if (names.stream().noneMatch(name -> name.startsWith(PACKAGE))) {
                throw new IllegalStateException("no classes of Smalt on the class path");
            }
            smalt = HexFormat.of().formatHex(digest.digest());
        }
        return smalt;
    }

    /** {@return whether a folder on the class path holds classes of Smalt, or a file that names which of them to use} */
    static boolean changes(Path folder) throws IOException {
        if (Files.isDirectory(folder.resolve(PACKAGE))) {
            return true;
        }
        var services = folder.resolve("META-INF/services");
        if (!Files.isDirectory(services)) {
            return false;
        }
        try (var files = Files.list(services)) {
            for (var file : files.toList()) {
                // a service of the JDK can name a class of Smalt too
                if (name(folder, file).startsWith(SERVICES) || Files.readString(file).contains(PACKAGE.replace('/', '.'))) {
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean jar(Path path) {
        return path.getFileName().toString().startsWith("smalt-") && path.getFileName().toString().endsWith(".jar");
    }

    private static boolean tests(Path path) {
        return path.endsWith("test-classes") || Files.isDirectory(path.resolve(PACKAGE + "testkit"))
                || Files.isDirectory(path.resolve(PACKAGE + "harness"));
    }

    private static String name(Path folder, Path file) {
        return folder.relativize(file).toString().replace('\\', '/');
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
