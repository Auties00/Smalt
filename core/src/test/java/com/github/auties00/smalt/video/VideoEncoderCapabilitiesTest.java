package com.github.auties00.smalt.video;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the capability settings of {@link VideoEncoderOptions} (chroma format, constant quality, profile) and their
 * checks in {@link VideoEncoders}: with the encoders of this module alone, which declare none of them, every request
 * is rejected before an encoder is created, and the registry lists nothing for them.
 */
@DisplayName("video encoder capability options")
class VideoEncoderCapabilitiesTest {
    private static VideoEncoderOptions.Builder options() {
        return VideoEncoderOptions.builder().size(16, 16).frameRate(new Rational(25, 1)).bitrate(100_000);
    }

    @Test
    @DisplayName("the options carry the chroma format, quality and profile, with value equality")
    void carried() {
        var plain = options().build();
        assertEquals(Optional.empty(), plain.chromaFormat());
        assertEquals(OptionalInt.empty(), plain.quality());
        assertEquals(Optional.empty(), plain.profile());
        var set = plain.toBuilder().chromaFormat(ChromaFormat.YUV444).quality(80).profile("4444XQ").build();
        assertEquals(Optional.of(ChromaFormat.YUV444), set.chromaFormat());
        assertEquals(OptionalInt.of(80), set.quality());
        assertEquals(Optional.of("4444xq"), set.profile(), "profile names are matched ignoring case");
        assertEquals(set, set.toBuilder().build());
        assertEquals(set.hashCode(), set.toBuilder().build().hashCode());
        assertNotEquals(plain, set);
        assertNotEquals(set, set.toBuilder().quality(81).build());
        assertTrue(set.toString().contains("chromaFormat=Optional[YUV444]"), set.toString());
        assertTrue(set.toString().contains("profile=Optional[4444xq]"), set.toString());
        assertEquals(plain, set.toBuilder().automaticChromaFormat().automaticQuality().automaticProfile().build());
    }

    @Test
    @DisplayName("a quality outside 0 to 100, a quality with real-time tuning and an empty profile are rejected")
    void validation() {
        assertThrows(IllegalArgumentException.class, () -> options().quality(-1).build());
        assertThrows(IllegalArgumentException.class, () -> options().quality(101).build());
        options().quality(0).build();
        options().quality(100).build();
        var realtime = assertThrows(IllegalArgumentException.class, () -> options().realtime(true).quality(50)
                .build());
        assertTrue(realtime.getMessage().contains("real-time"), realtime.getMessage());
        assertThrows(IllegalArgumentException.class, () -> options().profile("").build());
        assertThrows(NullPointerException.class, () -> options().profile(null));
        assertThrows(NullPointerException.class, () -> options().chromaFormat(null));
    }

    @Test
    @DisplayName("a codec whose provider declares no capability rejects each request as unsupported")
    void rejections() throws MediaException.Unsupported, MediaException.LimitExceeded {
        assertTrue(VideoEncoders.isSupported(Codec.RAW_VIDEO));
        assertEquals(Set.of(), VideoEncoders.chromaFormats(Codec.RAW_VIDEO));
        assertFalse(VideoEncoders.encodesQuality(Codec.RAW_VIDEO));
        assertEquals(Set.of(), VideoEncoders.profiles(Codec.RAW_VIDEO));
        assertFalse(VideoEncoders.encodesAlphaInBand(Codec.RAW_VIDEO));
        var chroma = assertThrows(MediaException.Unsupported.class, () -> VideoEncoders.create(Codec.RAW_VIDEO,
                options().chromaFormat(ChromaFormat.YUV420).build()));
        assertTrue(chroma.getMessage().contains("YUV420"), chroma.getMessage());
        var quality = assertThrows(MediaException.Unsupported.class, () -> VideoEncoders.create(Codec.RAW_VIDEO,
                options().quality(50).build()));
        assertTrue(quality.getMessage().contains("quality"), quality.getMessage());
        var profile = assertThrows(MediaException.Unsupported.class, () -> VideoEncoders.create(Codec.RAW_VIDEO,
                options().profile("main").build()));
        assertTrue(profile.getMessage().contains("main"), profile.getMessage());
        VideoEncoders.create(Codec.RAW_VIDEO, options().build()).close();
    }

    @Test
    @DisplayName("a codec no artifact encodes has no capability")
    void unknownCodec() {
        assertEquals(Set.of(), VideoEncoders.chromaFormats(Codec.THEORA));
        assertFalse(VideoEncoders.encodesQuality(Codec.THEORA));
        assertEquals(Set.of(), VideoEncoders.profiles(Codec.THEORA));
        assertFalse(VideoEncoders.encodesAlpha(Codec.THEORA));
        assertFalse(VideoEncoders.encodesAlphaInBand(Codec.THEORA));
    }
}
