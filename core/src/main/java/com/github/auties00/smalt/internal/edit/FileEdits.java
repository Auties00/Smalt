package com.github.auties00.smalt.internal.edit;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.IoFunction;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.io.Output;
import com.github.auties00.smalt.internal.io.ReopeningChannel;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.Objects;

/**
 * Applies an {@link EditPlan} to a file, in place when the plan allows it and otherwise by
 * writing a temporary file next to the original and moving it over the original.
 *
 * <p>The class is stateless and thread-safe; concurrent edits of the same file are not.
 */
public final class FileEdits {
    /**
     * Prevents instantiation.
     */
    private FileEdits() {
        throw new AssertionError();
    }

    /**
     * Plans and applies an edit of a file.
     *
     * <p>The file is opened for reading and handed to {@code planner}. When the plan is
     * {@linkplain EditPlan#isIdentity(long) the identity} or otherwise
     * {@linkplain EditPlan#reproduces(MediaSource) reproduces} the original, nothing is written. When it is
     * {@linkplain EditPlan#isInPlace() in place} and {@code allowInPlace} is set, its literal
     * pieces are written over the original and the file is truncated or extended to the plan's
     * length. Otherwise the whole output is streamed to a temporary file in the same directory,
     * which then replaces the original, atomically where the file system supports it. The temporary file takes
     * the original's POSIX permissions (and its owner and group where the process may set them), and a symbolic
     * link is resolved first, so that the file it points to is replaced and the link kept.
     *
     * @param file the file to edit
     * @param allowInPlace whether the original may be modified in place
     * @param planner builds the plan from the opened original
     * @return how the file was changed
     * @throws IOException if reading or writing the file fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static Outcome apply(Path file, boolean allowInPlace, IoFunction<MediaSource, EditPlan, MediaException> planner)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(planner, "planner");
        EditPlan plan;
        long originalLength;
        var source = MediaSource.of(file);
        try {
            originalLength = source.size();
            plan = planner.apply(source);
            if (plan.isIdentity(originalLength) || plan.reproduces(source)) {
                return Outcome.UNCHANGED;
            }
            if (!allowInPlace || !plan.isInPlace()) {
                rewrite(file, source, plan);
                return Outcome.REWRITTEN;
            }
        } finally {
            source.close();
        }
        writeInPlace(file, plan);
        return Outcome.IN_PLACE;
    }

    /**
     * Names how {@link #apply(Path, boolean, Function)} changed a file.
     */
    public enum Outcome {
        /**
         * The plan reproduced the file, which was left untouched.
         */
        UNCHANGED,

        /**
         * The changed bytes were written over the original.
         */
        IN_PLACE,

        /**
         * The file was rewritten and replaced.
         */
        REWRITTEN
    }

    /**
     * Writes the literal pieces of an in-place plan over the original and sets its length.
     *
     * @param file the original, overwritten
     * @param plan the in-place plan
     * @throws IOException if writing fails
     */
    private static void writeInPlace(Path file, EditPlan plan) throws IOException {
        // the edit runs to its end whatever interrupts the thread, so that no file is left half edited: an interrupt
        // stays set for the caller, and the file is opened again when the JDK closes it for one
        ReopeningChannel.Opener opener = () -> FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try (var channel = new ReopeningChannel(opener.open(), opener)) {
            var position = 0L;
            for (var piece : plan.pieces()) {
                if (piece instanceof EditPlan.Bytes(var data)) {
                    channel.writeUninterruptibly(ByteBuffer.wrap(data), position);
                }
                position += piece.length();
            }
            channel.runUninterruptibly(open -> {
                if (open.size() > plan.length()) {
                    open.truncate(plan.length());
                }
            });
            channel.runUninterruptibly(open -> open.force(true));
        }
    }

    /**
     * Streams the whole output to a temporary file and moves it over the original.
     *
     * @param file the original
     * @param source the opened original, closed before the move
     * @param plan the edits to apply
     * @throws IOException if writing or moving fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    private static void rewrite(Path file, MediaSource source, EditPlan plan) throws IOException,
            MediaException.Malformed, MediaException.LimitExceeded, InterruptedException {
        // a symbolic link keeps pointing at the edited file
        var target = file.toRealPath();
        var temporary = Files.createTempFile(target.getParent(), ".smalt-edit-", ".tmp");
        var moved = false;
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                 var sink = MediaSink.of(channel)) {
                plan.writeTo(source, sink);
                sink.finish();
                channel.force(true);
            }
            source.close();
            // after the write, so that the permissions of a read-only original do not keep it from being written
            keepAttributes(target, temporary);
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // the temporary file is left behind; the original is intact
                }
            }
        }
    }

    /**
     * Gives the temporary file that replaces an original the original's POSIX permissions, and its owner and group,
     * where the process and the file system may set them.
     *
     * @param original the file being replaced
     * @param temporary the file that replaces it
     * @throws IOException if the attributes of the original cannot be read
     */
    private static void keepAttributes(Path original, Path temporary) throws IOException {
        var from = Files.getFileAttributeView(original, PosixFileAttributeView.class);
        var to = Files.getFileAttributeView(temporary, PosixFileAttributeView.class);
        if (from == null || to == null) {
            return;
        }
        var attributes = from.readAttributes();
        // only a privileged process may give a file away, so the owner and group are kept where they can be; they
        // come before the permissions, which a change of owner can clear
        try {
            to.setOwner(attributes.owner());
        } catch (FileSystemException ignored) {
            // the file stays the process's own
        }
        try {
            to.setGroup(attributes.group());
        } catch (FileSystemException ignored) {
            // the file keeps the process's group
        }
        try {
            to.setPermissions(attributes.permissions());
        } catch (FileSystemException ignored) {
            // a file system that refuses chmod keeps its own permissions for the file
        }
    }

    /**
     * Applies a plan to an in-memory original.
     *
     * @param original the original bytes
     * @param plan the edits to apply
     * @return the output bytes
     * @throws MediaException.Malformed if a copied range runs past the end of the original
     * @throws MediaException.LimitExceeded if a transformed range exceeds the limits
     * @throws MediaException.CapacityExceeded if the output does not fit an array
     */
    public static byte[] apply(byte[] original, EditPlan plan)
            throws MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded {
        if (plan.length() > Integer.MAX_VALUE - 16) {
            throw new MediaException.CapacityExceeded("edited file of " + plan.length()
                    + " bytes does not fit an array");
        }
        var sink = MediaSink.memory();
        plan.writeTo(Input.of(MediaSource.of(original)), Output.of(sink));
        return sink.toByteArray();
    }
}
