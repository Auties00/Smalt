package com.github.auties00.smalt.harness.edits;

import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.RichMedia;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

/**
 * What an edit of tags does to the file on the disk. The rules are those of a user who asked for another title: the file
 * keeps its attributes, whichever plan the edit takes, and the answer to a read-only file does not depend on the plan.
 */
@Tag("harness")
@Tag("harness-edits")
@DisplayName("Edits: the attributes of the file")
class FileAttributesTest {
    @TestFactory
    @DisplayName("an edit keeps the attributes of the file")
    Stream<DynamicTest> attributes() throws Exception {
        return Check.of(FileAttributesTest.class).cases("attributes", List.of(new Case<>("mp3", "this-system", false),
                new Case<>("mp3", "linux-under-windows", true)), (linux, run) -> {
            var song = Corpus.file(RichMedia.files().stream().filter(media -> media.name().equals("id3v2-cover-xing"))
                    .findFirst().orElseThrow().recipe()).toAbsolutePath();
            judge(linux ? linux(song) : FileAttributes.run(song, Scratch.directory("edits").toAbsolutePath()), run);
        });
    }

    /**
     * Runs the edits in a Linux system of Windows, which {@code smalt.harness.wsl} names as
     * {@code <distribution>:<home of its JDK>}.
     */
    private static Map<?, ?> linux(Path song) throws Exception {
        Skip.unless(File.separatorChar == '\\', "platform:windows", "the other case tests this system");
        var setting = Skip.setting("smalt.harness.wsl", "SMALT_HARNESS_WSL");
        Skip.when(setting.isBlank(), "env:wsl", "smalt.harness.wsl names no Linux system and JDK");
        var separator = setting.indexOf(':');
        // one archive with what the program needs: thousands of class files through the shared drive take minutes
        var archive = Scratch.directory("edits").resolve("attributes.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(archive))) {
            for (var origin : List.of(TagEditor.class, FileAttributes.class, Json.class)) {
                var root = Path.of(origin.getProtectionDomain().getCodeSource().getLocation().toURI());
                if (Files.isDirectory(root)) {
                    try (var files = Files.walk(root)) {
                        for (var file : files.filter(Files::isRegularFile).toList()) {
                            add(jar, root.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file),
                                    origin == TagEditor.class);
                        }
                    }
                } else {
                    try (var packed = new JarFile(root.toFile())) {
                        for (var entry : packed.stream().filter(file -> !file.isDirectory()).toList()) {
                            add(jar, entry.getName(), packed.getInputStream(entry).readAllBytes(),
                                    origin == TagEditor.class);
                        }
                    }
                }
            }
        }
        var command = "d=$(mktemp -d) && '" + setting.substring(separator + 1) + "/bin/java' -Xmx256m --add-modules"
                + " jdk.incubator.vector -cp '" + mounted(archive) + "' " + FileAttributes.class.getName() + " '"
                + mounted(song) + "' \"$d\"; s=$?; rm -rf \"$d\"; exit $s";
        // the command goes through a file: the quotes of an argument do not survive the way into the other system
        var script = Files.writeString(Scratch.directory("edits").resolve("attributes.sh"), command);
        var process = new ProcessBuilder("wsl.exe", "-d", setting.substring(0, separator), "--", "bash", mounted(script))
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(5, TimeUnit.MINUTES) || process.exitValue() != 0) {
            throw new IllegalStateException("the run in " + setting + " failed: " + output);
        }
        return (Map<?, ?>) Json.parse(output.lines().filter(line -> line.startsWith("RESULT ")).findFirst()
                .orElseThrow().substring(7));
    }

    /** Adds the classes of core, or of the tests only those the program uses. */
    private static void add(JarOutputStream jar, String name, byte[] data, boolean core) throws Exception {
        if (core ? !name.equals("META-INF/MANIFEST.MF") : name.matches(
                ".*/(harness/edits/(FileAttributes|Folders)|testkit/harness/Json)(\\$.*)?\\.class")) {
            jar.putNextEntry(new JarEntry(name));
            jar.write(data);
            jar.closeEntry();
        }
    }

    private static String mounted(Path path) {
        var text = path.toAbsolutePath().toString().replace('\\', '/');
        return "/mnt/" + Character.toLowerCase(text.charAt(0)) + text.substring(2);
    }

    static void judge(Map<?, ?> results, CaseRun run) {
        run.measure("results", results);
        for (var entry : results.entrySet()) {
            var name = entry.getKey().toString();
            var result = Json.at(entry.getValue(), "result").toString();
            var changed = Json.at(entry.getValue(), "changed").toString().equals("true");
            run.expect("result", changed == !result.equals("REFUSED"), name + ": " + result + ", but the file "
                    + (changed ? "changed" : "did not change"));
            run.expect("plan", !name.endsWith("rewritten") || !result.equals("IN_PLACE"), name + ": " + result);
            run.expect("temporary-files", Json.at(entry.getValue(), "files").toString().equals("1"), name + ": "
                    + Json.at(entry.getValue(), "files") + " files are left");
            var before = (Map<?, ?>) Json.at(entry.getValue(), "before");
            for (var attribute : before.entrySet()) {
                var after = Json.at(entry.getValue(), "after", attribute.getKey());
                run.expect("attribute." + attribute.getKey(), attribute.getValue().toString().equals(after.toString()),
                        name + ": " + attribute.getValue() + " became " + after);
            }
        }
        var inPlace = Json.at(results, "read-only/in-place", "result").toString().equals("REFUSED");
        var rewritten = Json.at(results, "read-only/rewritten", "result").toString().equals("REFUSED");
        // Linux and macOS let a file be replaced that may not be written, and ExifTool does both as well: -overwrite_original puts
        // a new file in its place, -overwrite_original_in_place refuses. Its mode and owner are compared above
        var posix = Json.at(results, "read-only/in-place", "before", "mode") != null;
        run.expect("read-only", posix ? inPlace && !rewritten : inPlace == rewritten, "in place " + (inPlace ? "refused" : "written")
                + ", as a new file " + (rewritten ? "refused" : "written"));
    }
}
