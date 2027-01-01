package com.github.auties00.smalt.harness.edits;

import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.testkit.harness.Json;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Edits files on the disk and prints what became of them as JSON. It is a program of its own, so that a Windows machine
 * can run it inside a Linux system too; it needs nothing but the classes of core and of the test kit.
 */
public final class FileAttributes {
    private FileAttributes() {
        throw new AssertionError();
    }

    /**
     * Runs the edits.
     *
     * @param arguments the audio file to edit copies of, and an existing directory on the file system to test
     */
    public static void main(String[] arguments) throws Exception {
        System.out.println("RESULT " + Json.write(run(Path.of(arguments[0]), Path.of(arguments[1]))));
    }

    /** {@return for each situation and plan, what the edit did and the attributes before and after} */
    static Map<String, Object> run(Path source, Path directory) throws Exception {
        var results = new LinkedHashMap<String, Object>();
        var views = directory.getFileSystem().supportedFileAttributeViews();
        for (var inPlace : new boolean[]{true, false}) {
            for (var situation : List.of("plain", "hidden", "restricted", "read-only", "link")) {
                if (situation.equals("hidden") && !views.contains("dos")
                        || (situation.equals("restricted") || situation.equals("link")) && !views.contains("posix")) {
                    continue;
                }
                var folder = Files.createTempDirectory(directory, "attributes");
                var file = Files.copy(source, folder.resolve("song.mp3"));
                // old enough that a file created anew has another time
                Files.getFileAttributeView(file, BasicFileAttributeView.class).setTimes(null, null,
                        FileTime.fromMillis(1_500_000_000_000L));
                var user = Files.getFileAttributeView(file, UserDefinedFileAttributeView.class);
                if (user != null) {
                    user.write("note", ByteBuffer.wrap("a note".getBytes(StandardCharsets.UTF_8)));
                }
                var edited = file;
                switch (situation) {
                    case "hidden" -> Files.getFileAttributeView(file, DosFileAttributeView.class).setHidden(true);
                    case "restricted" -> Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(
                            "rw-r-----"));
                    case "read-only" -> readOnly(file, true);
                    case "link" -> edited = Files.createSymbolicLink(folder.resolve("link.mp3"), file);
                    default -> {
                    }
                }
                var before = attributes(edited, file);
                var bytes = Files.readAllBytes(file);
                String result;
                try {
                    // too long for the space the old tags leave, unless it goes in place
                    var tags = TagEditor.read(edited).toBuilder().set(StandardTag.TITLE, inPlace ? "New" : "New title")
                            .build();
                    result = TagEditor.write(edited, tags, TagWriteOptions.builder().inPlace(inPlace).build()).name();
                } catch (IOException refusal) {
                    result = "REFUSED";
                }
                var entry = new LinkedHashMap<String, Object>();
                entry.put("result", result);
                entry.put("changed", !Arrays.equals(bytes, Files.readAllBytes(file)));
                entry.put("before", before);
                entry.put("after", attributes(edited, file));
                try (var all = Files.list(folder)) {
                    entry.put("files", all.count() - (situation.equals("link") ? 1 : 0));
                }
                results.put(situation + "/" + (inPlace ? "in-place" : "rewritten"), entry);
                readOnly(file, false);
                Folders.delete(folder);
            }
        }
        return results;
    }

    private static void readOnly(Path file, boolean on) throws IOException {
        if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(on ? "r--r--r--" : "rw-r--r--"));
        } else {
            Files.getFileAttributeView(file, DosFileAttributeView.class).setReadOnly(on);
        }
    }

    /** Lists the attributes an edit of the contents has no business with: all but the size and the change times. */
    private static Map<String, Object> attributes(Path path, Path file) throws IOException {
        var attributes = new TreeMap<String, Object>();
        attributes.put("link", Files.isSymbolicLink(path));
        var dos = Files.getFileAttributeView(file, DosFileAttributeView.class);
        var posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        if (posix != null) {
            var values = posix.readAttributes();
            attributes.put("mode", PosixFilePermissions.toString(values.permissions()));
            attributes.put("owner", values.owner().getName());
            attributes.put("group", values.group().getName());
        } else if (dos != null) {
            var values = dos.readAttributes();
            attributes.put("hidden", values.isHidden());
            attributes.put("read-only", values.isReadOnly());
            attributes.put("system", values.isSystem());
            attributes.put("created", Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    .creationTime().toMillis());
            attributes.put("access", Files.getFileAttributeView(file, AclFileAttributeView.class).getAcl().toString());
        }
        var user = Files.getFileAttributeView(file, UserDefinedFileAttributeView.class);
        if (user != null) {
            var values = new TreeMap<String, String>();
            for (var name : user.list()) {
                var value = ByteBuffer.allocate(user.size(name));
                user.read(name, value);
                // the drive between Windows and Linux keeps its own attribute, in bytes
                values.put(name, name.equals("DOSATTRIB") ? "" : new String(value.array(), StandardCharsets.UTF_8));
            }
            attributes.put("user", values.toString());
        }
        return attributes;
    }
}
