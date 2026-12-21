package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers the track the audio setup information of encrypted packed audio describes: its priming, counted at the AAC
 * core rate, and the HE-AAC configuration over the core of the ADTS headers.
 */
@DisplayName("Packed audio setup information")
class SetupDemuxerTest {
    private static AudioTrack adts(int rate, String config) {
        return AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(Rational.timeBaseOf(rate)).sampleRate(rate)
                .layout(ChannelLayout.STEREO).codecConfig(HexFormat.of().parseHex(config)).build();
    }

    @Test
    @DisplayName("takes the HE-AAC configuration and its output rate, and counts the priming at the core rate")
    void heAac() throws Exception {
        var core = adts(22050, "1390");
        var config = HexFormat.of().parseHex("2b920800");
        var described = SetupDemuxer.describe(core, new PackedAudioSource.Setup("zach", 1024, config));
        assertEquals(44100, described.sampleRate());
        assertArrayEquals(config, described.codecConfig().orElseThrow());
        assertEquals(2048, described.skipSamples());
        assertEquals(core.timeBase(), described.timeBase());
    }

    @Test
    @DisplayName("keeps the configuration of Low Complexity or of a setup over another core, and takes the priming")
    void lowComplexity() throws Exception {
        var track = adts(48000, "1190");
        var described = SetupDemuxer.describe(track, new PackedAudioSource.Setup("zaac", 1024,
                HexFormat.of().parseHex("1190")));
        assertEquals(48000, described.sampleRate());
        assertArrayEquals(HexFormat.of().parseHex("1190"), described.codecConfig().orElseThrow());
        assertEquals(1024, described.skipSamples());
        // an HE-AAC setup whose core is another rate than the headers' is not the stream's
        var other = SetupDemuxer.describe(adts(24000, "1310"), new PackedAudioSource.Setup("zach", 0,
                HexFormat.of().parseHex("2b920800")));
        assertEquals(24000, other.sampleRate());
        assertArrayEquals(HexFormat.of().parseHex("1310"), other.codecConfig().orElseThrow());
    }
}
