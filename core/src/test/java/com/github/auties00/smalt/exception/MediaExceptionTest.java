package com.github.auties00.smalt.exception;

import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.track.Codec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the data each {@link MediaException} subtype carries, its validation and its serialized form.
 */
@DisplayName("MediaException")
class MediaExceptionTest {
    @SuppressWarnings("unchecked")
    private static <T> T roundTrip(T value) throws IOException, ClassNotFoundException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new ObjectOutputStream(bytes)) {
            output.writeObject(value);
        }
        try (var input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return (T) input.readObject();
        }
    }

    @Nested
    @DisplayName("Malformed")
    class MalformedTest {
        @Test
        @DisplayName("reports no position unless one is given")
        void position() {
            assertEquals(OptionalLong.empty(), new MediaException.Malformed("x").position());
            assertEquals(OptionalLong.empty(), new MediaException.Malformed("x", new IllegalStateException()).position());
            assertEquals(OptionalLong.of(0), new MediaException.Malformed("x", 0).position());
            var cause = new IllegalStateException();
            var located = new MediaException.Malformed("x", 42, cause);
            assertEquals(OptionalLong.of(42), located.position());
            assertSame(cause, located.getCause());
        }

        @Test
        @DisplayName("rejects a negative position")
        void negative() {
            assertThrows(IllegalArgumentException.class, () -> new MediaException.Malformed("x", -1));
            assertThrows(IllegalArgumentException.class, () -> new MediaException.Malformed("x", -1, null));
        }

        @Test
        @DisplayName("keeps the position across serialization")
        void serialization() throws IOException, ClassNotFoundException {
            assertEquals(OptionalLong.of(7), roundTrip(new MediaException.Malformed("x", 7)).position());
        }
    }

    @Nested
    @DisplayName("Unsupported")
    class UnsupportedTest {
        @Test
        @DisplayName("a missing track codec reports the codec and the artifact")
        void missingTrackCodec() {
            var exception = new MediaException.Unsupported.MissingCodec(Codec.H264, "missing", "smalt-mpeg");
            assertEquals(Optional.of(Codec.H264), exception.codec());
            assertEquals(Optional.empty(), exception.format());
            assertEquals(Optional.of("smalt-mpeg"), exception.artifact());
            assertEquals("missing", exception.getMessage());
            assertEquals(Optional.empty(), new MediaException.Unsupported.MissingCodec(Codec.H264, "m", null).artifact());
        }

        @Test
        @DisplayName("a missing image codec reports the format")
        void missingImageCodec() {
            var exception = new MediaException.Unsupported.MissingCodec(ImageFormat.JXL, "missing", null);
            assertEquals(Optional.empty(), exception.codec());
            assertEquals(Optional.of(ImageFormat.JXL), exception.format());
        }

        @Test
        @DisplayName("rejects a null codec, format or feature")
        void nulls() {
            assertThrows(NullPointerException.class,
                    () -> new MediaException.Unsupported.MissingCodec((Codec) null, "m", null));
            assertThrows(NullPointerException.class,
                    () -> new MediaException.Unsupported.MissingCodec((ImageFormat) null, "m", null));
            assertThrows(NullPointerException.class, () -> new MediaException.Unsupported.Feature(null, "m"));
        }

        @Test
        @DisplayName("a feature reports its name and cause")
        void feature() {
            var cause = new IllegalStateException();
            var exception = new MediaException.Unsupported.Feature("jpeg arithmetic coding", "m", cause);
            assertEquals("jpeg arithmetic coding", exception.feature());
            assertSame(cause, exception.getCause());
        }

        @Test
        @DisplayName("keeps its data across serialization")
        void serialization() throws IOException, ClassNotFoundException {
            var codec = roundTrip(new MediaException.Unsupported.MissingCodec(Codec.AV1, "m", "smalt-video"));
            assertEquals(Optional.of(Codec.AV1), codec.codec());
            assertEquals(Optional.of("smalt-video"), codec.artifact());
            assertEquals("hdr", roundTrip(new MediaException.Unsupported.Feature("hdr", "m")).feature());
        }
    }

    @Nested
    @DisplayName("MissingKey")
    class MissingKeyTest {
        @Test
        @DisplayName("copies the key identifier in and out")
        void copies() throws IOException, ClassNotFoundException {
            var id = new byte[]{1, 2, 3};
            var exception = new MediaException.MissingKey(id, "m");
            id[0] = 9;
            assertArrayEquals(new byte[]{1, 2, 3}, exception.keyId());
            assertNotSame(exception.keyId(), exception.keyId());
            assertArrayEquals(new byte[]{1, 2, 3}, roundTrip(exception).keyId());
        }
    }

    @Nested
    @DisplayName("LimitExceeded")
    class LimitExceededTest {
        @ParameterizedTest(name = "{0}")
        @EnumSource(MediaException.LimitExceeded.Limit.class)
        @DisplayName("reports the bound and the values")
        void values(MediaException.LimitExceeded.Limit limit) throws IOException, ClassNotFoundException {
            var exception = new MediaException.LimitExceeded(limit, 11, 10, "m");
            assertEquals(limit, exception.limit());
            assertEquals(11, exception.requested());
            assertEquals(10, exception.allowed());
            var copy = roundTrip(exception);
            assertEquals(limit, copy.limit());
            assertEquals(11, copy.requested());
            assertEquals(10, copy.allowed());
        }

        @Test
        @DisplayName("rejects a request within the bound and a null bound")
        void within() {
            assertThrows(IllegalArgumentException.class,
                    () -> new MediaException.LimitExceeded(MediaException.LimitExceeded.Limit.BYTES, 10, 10, "m"));
            assertThrows(NullPointerException.class, () -> new MediaException.LimitExceeded(null, 11, 10, "m"));
        }

        @Test
        @DisplayName("the transitional constructor names no bound")
        void transitional() {
            assertNull(new MediaException.LimitExceeded("m").limit());
        }
    }

    @Test
    @DisplayName("a capacity failure is its own subtype")
    void capacity() throws IOException, ClassNotFoundException {
        MediaException exception = new MediaException.CapacityExceeded("too large for RIFF");
        assertInstanceOf(MediaException.CapacityExceeded.class, roundTrip(exception));
        assertEquals("too large for RIFF", exception.getMessage());
    }
}
