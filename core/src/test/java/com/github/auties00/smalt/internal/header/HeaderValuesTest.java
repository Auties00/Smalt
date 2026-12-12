package com.github.auties00.smalt.internal.header;

import com.github.auties00.smalt.testkit.ValueContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers the value semantics of the shared header records and the DV profile detection from a frame's header block
 * and VAUX packs, with and without a source pack.
 */
@DisplayName("shared header values")
class HeaderValuesTest {
    @Test
    @DisplayName("FLAC STREAMINFO compares every field, the MD5 by content")
    void flacStreamInfo() throws Exception {
        var md5 = new byte[16];
        var other = new byte[16];
        other[3] = 1;
        ValueContract.check(() -> new FlacStreamInfo(16, 4096, 1, 2, 44100, 2, 16, 10, md5.clone()), List.of(
                new FlacStreamInfo(17, 4096, 1, 2, 44100, 2, 16, 10, md5),
                new FlacStreamInfo(16, 4095, 1, 2, 44100, 2, 16, 10, md5),
                new FlacStreamInfo(16, 4096, 9, 2, 44100, 2, 16, 10, md5),
                new FlacStreamInfo(16, 4096, 1, 9, 44100, 2, 16, 10, md5),
                new FlacStreamInfo(16, 4096, 1, 2, 48000, 2, 16, 10, md5),
                new FlacStreamInfo(16, 4096, 1, 2, 44100, 1, 16, 10, md5),
                new FlacStreamInfo(16, 4096, 1, 2, 44100, 2, 24, 10, md5),
                new FlacStreamInfo(16, 4096, 1, 2, 44100, 2, 16, 11, md5),
                new FlacStreamInfo(16, 4096, 1, 2, 44100, 2, 16, 10, other)));
    }

    @Test
    @DisplayName("Opus headers compare every field, the mapping table by content")
    void opusHeader() throws Exception {
        var mapping = new byte[]{0, 1};
        ValueContract.check(() -> new OpusHeader(1, 2, 312, 48000, 0, 1, 1, 1, mapping), List.of(
                new OpusHeader(2, 2, 312, 48000, 0, 1, 1, 1, mapping),
                new OpusHeader(1, 3, 312, 48000, 0, 1, 1, 1, mapping),
                new OpusHeader(1, 2, 313, 48000, 0, 1, 1, 1, mapping),
                new OpusHeader(1, 2, 312, 44100, 0, 1, 1, 1, mapping),
                new OpusHeader(1, 2, 312, 48000, 5, 1, 1, 1, mapping),
                new OpusHeader(1, 2, 312, 48000, 0, 2, 1, 1, mapping),
                new OpusHeader(1, 2, 312, 48000, 0, 1, 2, 1, mapping),
                new OpusHeader(1, 2, 312, 48000, 0, 1, 1, 0, mapping),
                new OpusHeader(1, 2, 312, 48000, 0, 1, 1, 1, new byte[]{1, 0})));
    }

    @ParameterizedTest(name = "{0} channels of family {1}")
    @CsvSource({"1,2,true", "4,2,true", "6,2,true", "9,3,true", "11,3,true", "5,2,false", "4,1,false",
            "0,2,false", "4,0,false", "250,2,false"})
    @DisplayName("Opus ambisonic layouts need a family of 2 or 3 and a square count, plus an optional pair")
    void ambisonicLayout(int channels, int family, boolean layout) {
        var result = OpusHeader.ambisonicLayout(channels, family);
        assertEquals(layout, result != null, String.valueOf(result));
        if (layout) {
            assertEquals(channels, result.channels());
        }
    }
}
