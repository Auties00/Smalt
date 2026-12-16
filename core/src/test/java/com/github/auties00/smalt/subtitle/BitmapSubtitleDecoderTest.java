package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the tracks {@link BitmapSubtitleDecoder} accepts and the rendering of {@link BitmapCue}s; the TTML image
 * documents it decodes are covered by {@link ImscConformanceTest}.
 */
@DisplayName("bitmap subtitle decoding")
class BitmapSubtitleDecoderTest {
    private static final Rational TICKS = Rational.timeBaseOf(90_000);

    static DataTrack track(Codec codec, byte[] config) {
        return DataTrack.builder().id(1).codec(codec).timeBase(TICKS).codecConfig(config).build();
    }

    @Nested
    @DisplayName("cues")
    class Cues {
        @Test
        @DisplayName("refuses a track of a text subtitle codec")
        void textCodec() {
            assertThrows(IllegalArgumentException.class, () -> new BitmapSubtitleDecoder(track(Codec.SUBRIP, null)));
        }

        @Test
        @DisplayName("refuses a bitmap subtitle codec that is carried, not decoded")
        void carriedCodec() {
            for (var codec : new Codec[]{Codec.SCTE27_SUBTITLE, Codec.PGS, Codec.DVB_SUBTITLE}) {
                assertThrows(MediaException.Unsupported.class, () -> new BitmapSubtitleDecoder(track(codec, null)),
                        codec.toString());
            }
        }

        @Test
        @DisplayName("renders the regions over a transparent canvas with source-over blending")
        void render() {
            var red = RgbaPicture.allocate(2, 1, true);
            red.pixels()[0] = (byte) 255;
            red.pixels()[3] = (byte) 255;
            red.pixels()[4] = (byte) 255;
            red.pixels()[7] = (byte) 128;
            var blue = RgbaPicture.allocate(1, 1, true);
            blue.pixels()[2] = (byte) 255;
            blue.pixels()[3] = (byte) 128;
            var cue = new BitmapCue(0, 1, 4, 2, List.of(new BitmapRegion(2, 1, red), new BitmapRegion(3, 1, blue)),
                    false);
            var canvas = cue.render().pixels();
            assertArrayEquals(new byte[]{(byte) 255, 0, 0, (byte) 255}, Arrays.copyOfRange(canvas, 24, 28));
            assertArrayEquals(new byte[]{85, 0, (byte) 170, (byte) 192}, Arrays.copyOfRange(canvas, 28, 32));
            assertEquals(0, canvas[3]);
        }
    }
}
