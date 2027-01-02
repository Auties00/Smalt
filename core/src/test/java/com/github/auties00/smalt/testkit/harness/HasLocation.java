package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.io.MediaSource;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;

/**
 * Asks Smalt whether a file holds a place, in the way that the Smalt under test has for it: the question on the file,
 * {@code TagEditor.hasLocation(file)} and {@code ImageMetadataEditor.hasLocation(file)}, or, where that does not exist, the older
 * one on what was read of the file, {@code MediaTags.hasLocation()} and {@code ImageMetadata.hasLocation()}. So the same checks
 * compile and run with both, and two versions can be compared.
 *
 * <p>The file is read in either case, so that one that cannot be read any more fails as it did. {@link #way()} says which
 * question was asked: the newer one looks at the whole file, the older one only at what the reader shows.
 */
public final class HasLocation {
    private static final String METADATA = "com.github.auties00.smalt.metadata.";

    private static final String PICTURES = "com.github.auties00.smalt.image.metadata.";

    private static final Question MEDIA = new Question(METADATA + "TagEditor", METADATA + "TagEditor", METADATA + "MediaTags");

    private HasLocation() {
        throw new AssertionError();
    }

    // The picture module is not on the path of every test
    private static final class Pictures {
        private static final Question QUESTION = new Question(PICTURES + "ImageMetadataEditor", PICTURES + "ImageMetadata",
                PICTURES + "ImageMetadata");
    }

    /** {@return whether a file of sound or video holds a place} */
    public static boolean inMedia(Path file) throws Exception {
        return MEDIA.ask(Path.class, file);
    }

    /** {@return the same of a file in memory} */
    public static boolean inMedia(byte[] file) throws Exception {
        return MEDIA.ask(byte[].class, file);
    }

    /** {@return the same of a source that can be read twice} */
    public static boolean inMedia(MediaSource file) throws Exception {
        return MEDIA.ask(MediaSource.class, file);
    }

    /** {@return whether a picture holds a place} */
    public static boolean inPicture(Path file) throws Exception {
        return Pictures.QUESTION.ask(Path.class, file);
    }

    /** {@return the same of a picture in memory} */
    public static boolean inPicture(byte[] file) throws Exception {
        return Pictures.QUESTION.ask(byte[].class, file);
    }

    /** {@return the same of a source that can be read twice} */
    public static boolean inPicture(MediaSource file) throws Exception {
        return Pictures.QUESTION.ask(MediaSource.class, file);
    }

    /** {@return {@code "file"} if Smalt is asked about the file, {@code "tags"} if about what was read of it} */
    public static String way() {
        return MEDIA.way();
    }

    /** {@return the same for pictures} */
    public static String pictureWay() {
        return Pictures.QUESTION.way();
    }

    // One pair of questions: the one on the file, and the reader with the one on what it returns.
    private static final class Question {
        private static final MethodHandles.Lookup LOOKUP = MethodHandles.publicLookup();

        private final Class<?> editor;
        private final Class<?> reader;
        private final Class<?> tags;
        private final MethodHandle onTags;

        Question(String editor, String reader, String tags) {
            try {
                this.editor = Class.forName(editor);
                this.reader = Class.forName(reader);
                this.tags = Class.forName(tags);
            } catch (ClassNotFoundException missing) {
                throw new AssertionError(missing);
            }
            var of = onFile(Path.class);
            onTags = of == null ? find(() -> LOOKUP.findVirtual(this.tags, "hasLocation", MethodType.methodType(boolean.class))) : null;
            if (of == null && onTags == null) {
                throw new AssertionError("neither " + editor + " nor " + tags + " has hasLocation");
            }
        }

        String way() {
            return onTags == null ? "file" : "tags";
        }

        boolean ask(Class<?> kind, Object file) throws Exception {
            try {
                var read = LOOKUP.findStatic(reader, "read", MethodType.methodType(tags, kind)).invoke(file);
                if (onTags != null) {
                    return (boolean) onTags.invoke(read);
                }
                var question = onFile(kind);
                if (question == null) {
                    throw new AssertionError(editor.getName() + ".hasLocation takes no " + kind.getSimpleName());
                }
                return (boolean) question.invoke(file);
            } catch (Exception | Error thrown) {
                throw thrown;
            } catch (Throwable thrown) {
                throw new AssertionError(thrown);
            }
        }

        private MethodHandle onFile(Class<?> kind) {
            return find(() -> LOOKUP.findStatic(editor, "hasLocation", MethodType.methodType(boolean.class, kind)));
        }

        private static MethodHandle find(Lookup lookup) {
            try {
                return lookup.find();
            } catch (NoSuchMethodException absent) {
                return null;
            } catch (IllegalAccessException hidden) {
                throw new AssertionError(hidden);
            }
        }
    }

    @FunctionalInterface
    private interface Lookup {
        MethodHandle find() throws NoSuchMethodException, IllegalAccessException;
    }
}
