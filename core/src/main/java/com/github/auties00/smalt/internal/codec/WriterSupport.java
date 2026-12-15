package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.provider.Artifacts;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Holds the checks the audio and video writers share: the codec a file gets, the declared
 * language and the tags.
 */
public final class WriterSupport {
    private WriterSupport() {
        throw new AssertionError();
    }

    /**
     * Checks an ISO 639-2 language code.
     *
     * @param language the code, or {@code null} for none
     * @return {@code language}
     * @throws IllegalArgumentException if the code is not three lowercase ASCII letters
     */
    public static String language(String language) {
        if (language != null && (language.length() != 3 || !language.chars().allMatch(c -> c >= 'a' && c <= 'z'))) {
            throw new IllegalArgumentException("language " + language + " is not an ISO 639-2 code");
        }
        return language;
    }

    /**
     * Picks the codec of a track written to a file profile.
     *
     * @param requested the codec the caller asked for, or empty for the profile's first encodable default
     * @param container the file profile
     * @param defaults the profile's default codecs of the track's kind, in order of preference
     * @param encodable whether an encoder is available for a codec
     * @param kind the kind of the track, for messages
     * @return the codec
     * @throws IllegalArgumentException if the profile cannot carry the requested codec, or carries no
     * track of the kind
     * @throws MediaException.Unsupported.MissingProvider if no encoder is available for the codec
     */
    public static Codec codec(Optional<Codec> requested, OutputContainer container, List<Codec> defaults,
                              Predicate<Codec> encodable, String kind)
            throws MediaException.Unsupported.MissingProvider {
        if (requested.isPresent()) {
            var codec = requested.get();
            if (!container.supports(codec)) {
                throw new IllegalArgumentException(container + " files cannot carry " + codec.displayName());
            }
            if (!encodable.test(codec)) {
                throw Artifacts.missingProvider(codec, "encodable", Artifacts.encoderOf(codec));
            }
            return codec;
        }
        for (var codec : defaults) {
            if (encodable.test(codec)) {
                return codec;
            }
        }
        if (defaults.isEmpty()) {
            throw new IllegalArgumentException(container + " files cannot carry " + kind);
        }
        var first = defaults.getFirst();
        throw Artifacts.missingProvider(first, "encodable", Artifacts.encoderOf(first));
    }

    /**
     * Picks the codec of a track written to a caller's muxer.
     *
     * @param requested the codec the caller asked for
     * @param encodable whether an encoder is available for a codec
     * @return the codec
     * @throws IllegalArgumentException if no codec was requested
     * @throws MediaException.Unsupported.MissingProvider if no encoder is available for the codec
     */
    public static Codec codec(Optional<Codec> requested, Predicate<Codec> encodable)
            throws MediaException.Unsupported.MissingProvider {
        var codec = requested.orElseThrow(() -> new IllegalArgumentException("a writer over a muxer needs a codec"));
        if (!encodable.test(codec)) {
            throw Artifacts.missingProvider(codec, "encodable", Artifacts.encoderOf(codec));
        }
        return codec;
    }

    /**
     * Checks that a muxer can store tags before anything is written.
     *
     * @param muxer the muxer about to receive the track
     * @param tags the tags, which need no support when empty
     * @throws MediaException.Unsupported.Feature if the tags are not empty and the muxer cannot store tags
     */
    public static void requireTags(Muxer muxer, MediaTags tags) throws MediaException.Unsupported.Feature {
        if (!tags.isEmpty() && !muxer.supportsTags()) {
            throw new MediaException.Unsupported.Feature("tags", muxer.getClass().getSimpleName()
                    + " cannot store tags");
        }
    }

    /**
     * Writes tags to a muxer whose track is declared.
     *
     * @param muxer the muxer whose track is declared
     * @param tags the tags, which are not written when empty
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void writeTags(Muxer muxer, MediaTags tags) throws IOException, MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        if (!tags.isEmpty()) {
            muxer.setTags(tags);
        }
    }

    /**
     * Declares the track of a writer, whose codec configuration the writer's own encoder made.
     *
     * @param muxer the muxer of the writer
     * @param track the track to add
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the muxer cannot carry the track under its options
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void addTrack(Muxer muxer, Track track) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, InterruptedException {
        try {
            muxer.addTrack(track);
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the writer's encoder made the codec configuration of the track", exception);
        }
    }

    /**
     * Writes a packet the writer's own encoder made.
     *
     * @param muxer the muxer of the writer
     * @param packet the packet to write
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the packet changes the codec configuration and the muxer cannot store
     * the change
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what the container can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void writePacket(Muxer muxer, Packet packet) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        try {
            muxer.writePacket(packet);
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the writer's encoder made the packet", exception);
        }
    }

    /**
     * Replaces the codec configuration of the writer's track with the final one its encoder reports.
     *
     * @param muxer the muxer of the writer
     * @param trackId the identifier of the track
     * @param config the final configuration
     * @throws IOException if rewriting the sink fails
     * @throws MediaException.CapacityExceeded if the output cannot hold the new configuration
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void updateCodecConfig(Muxer muxer, int trackId, byte[] config) throws IOException,
            MediaException.CapacityExceeded, InterruptedException {
        try {
            muxer.updateCodecConfig(trackId, config);
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the writer's encoder made the configuration", exception);
        }
    }

    /**
     * Completes the output of a writer, which holds no subtitle document for its muxer to parse.
     *
     * @param muxer the muxer of the writer
     * @throws IOException if writing the sink fails
     * @throws MediaException.CapacityExceeded if the completed output exceeds what the container can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void finish(Muxer muxer) throws IOException, MediaException.CapacityExceeded, InterruptedException {
        try {
            muxer.finish();
        } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
            throw new AssertionError("a writer's muxer parses no data it holds back", exception);
        }
    }
}
