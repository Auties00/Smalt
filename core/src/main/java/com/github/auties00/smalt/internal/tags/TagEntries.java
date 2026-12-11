package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.metadata.MediaTags;

/**
 * Builds the tag entries a tag parser reads from a file, checking them first: a key or value that
 * {@link MediaTags.Entry} rejects as an argument is malformed input when a file declares it.
 */
final class TagEntries {
    /**
     * Prevents instantiation.
     */
    private TagEntries() {
        throw new AssertionError();
    }

    /**
     * Returns the entry of a key and value read from a file.
     *
     * @param key the key as the file declares it
     * @param value the value as the file declares it
     * @return the entry
     * @throws MediaException.Malformed if the key is blank or holds {@code '='} or a control character, or the
     * value holds a NUL character
     */
    static MediaTags.Entry entry(String key, String value) throws MediaException.Malformed {
        check(key, value);
        return new MediaTags.Entry(key, value);
    }

    /**
     * Appends a key and value read from a file to a builder.
     *
     * @param builder the tags the entry is added to
     * @param key the key as the file declares it
     * @param value the value as the file declares it
     * @throws MediaException.Malformed if the key or the value is invalid, as {@link #entry} describes
     */
    static void add(MediaTags.Builder builder, String key, String value) throws MediaException.Malformed {
        check(key, value);
        builder.add(key, value);
    }

    /**
     * Checks a key and value with the rules of {@link MediaTags.Entry}.
     *
     * @param key the key as the file declares it
     * @param value the value as the file declares it
     * @throws MediaException.Malformed if the key or the value is invalid
     */
    private static void check(String key, String value) throws MediaException.Malformed {
        if (key.isBlank()) {
            throw new MediaException.Malformed("a tag of the file has a blank key");
        }
        for (var i = 0; i < key.length(); i++) {
            var c = key.charAt(i);
            if (c == '=' || c < 0x20 || c == 0x7F) {
                throw new MediaException.Malformed("the tag key \"" + key + "\" of the file holds an invalid character");
            }
        }
        if (value.indexOf('\0') >= 0) {
            throw new MediaException.Malformed("the value of tag \"" + key + "\" of the file holds a NUL character");
        }
    }
}
