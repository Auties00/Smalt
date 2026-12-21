package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that a tag edit that rewrites a file through a temporary file keeps the file's permissions and edits the
 * target of a symbolic link rather than replacing the link.
 */
@DisplayName("A rewriting tag edit")
class TagRewriteFileTest {
    private static final TagWriteOptions REWRITE = TagWriteOptions.builder().inPlace(false).build();

    /** Builds a short 16-bit mono WAV. */
    private static byte[] wav() {
        var frames = 800;
        var file = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN);
        file.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + frames * 2)
                .put("WAVE".getBytes(StandardCharsets.US_ASCII));
        file.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16);
        file.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(frames * 2);
        return file.array();
    }

    private static MediaTags titled(String title) {
        return MediaTags.builder().set(StandardTag.TITLE, title).build();
    }

    @Test
    @DisplayName("keeps the POSIX permissions of the file")
    void keepsPermissions(@TempDir Path directory) throws Exception {
        var file = Files.write(directory.resolve("song.wav"), wav());
        Skip.unless(Files.getFileAttributeView(file, PosixFileAttributeView.class) != null, "platform:posix",
                "the file system has no POSIX permissions");
        var permissions = PosixFilePermissions.fromString("rw-r--r--");
        Files.setPosixFilePermissions(file, permissions);
        assertEquals(TagWriteResult.REWRITTEN, TagEditor.write(file, titled("Rewritten"), REWRITE));
        assertEquals("Rewritten", TagEditor.read(file).get(StandardTag.TITLE).orElseThrow());
        assertEquals(permissions, Files.getPosixFilePermissions(file));
    }

    @Test
    @DisplayName("rewrites a read-only file and keeps it read-only")
    void keepsReadOnly(@TempDir Path directory) throws Exception {
        var file = Files.write(directory.resolve("song.wav"), wav());
        Skip.unless(Files.getFileAttributeView(file, PosixFileAttributeView.class) != null, "platform:posix",
                "the file system has no POSIX permissions");
        var permissions = PosixFilePermissions.fromString("r--r--r--");
        Files.setPosixFilePermissions(file, permissions);
        assertEquals(TagWriteResult.REWRITTEN, TagEditor.write(file, titled("Read only"), REWRITE));
        assertEquals("Read only", TagEditor.read(file).get(StandardTag.TITLE).orElseThrow());
        assertEquals(permissions, Files.getPosixFilePermissions(file));
    }

    @Test
    @DisplayName("edits the target of a symbolic link and keeps the link")
    void followsSymbolicLink(@TempDir Path directory) throws Exception {
        var target = Files.write(directory.resolve("song.wav"), wav());
        var linkDirectory = Files.createDirectory(directory.resolve("links"));
        var link = linkDirectory.resolve("link.wav");
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | FileSystemException exception) {
            Skip.when(true, "platform:symbolic-links", "this account cannot create symbolic links: " + exception);
        }
        assertEquals(TagWriteResult.REWRITTEN, TagEditor.write(link, titled("Through the link"), REWRITE));
        assertTrue(Files.isSymbolicLink(link), "the link is still a link");
        assertEquals(target, Files.readSymbolicLink(link));
        assertEquals("Through the link", TagEditor.read(target).get(StandardTag.TITLE).orElseThrow());
        try (var listing = Files.list(linkDirectory)) {
            assertEquals(1, listing.count(), "no temporary file is left beside the link");
        }
    }
}
