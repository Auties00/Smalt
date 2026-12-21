package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Covers the output format {@link AacExtensions} declares without an AAC decoder, as core alone has: the rate and
 * layout an {@code AudioSpecificConfig} signals explicitly, and the container's rate for an implicit signaling.
 */
@DisplayName("AAC extensions without a decoder")
class AacExtensionsTest {
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            // object type 5, 22.05 kHz stereo core, 44.1 kHz extension, Low Complexity underneath
            "SBR object type, 2b920800, 2, 44100, 2",
            // object type 29, mono core with parametric stereo
            "PS object type, eb8a0800, 1, 44100, 2",
            // Low Complexity, then the sync extension 0x2B7 with sbrPresentFlag and a 44.1 kHz extension
            "backward-compatible SBR, 139056e5a0, 2, 44100, 2",
            // the same over a mono core, then the sync extension 0x548 with psPresentFlag
            "backward-compatible PS, 138856e5a54880, 1, 44100, 2",
            // Low Complexity at 22.05 kHz alone: only a decode finds an implicit extension
            "implicit, 1390, 2, 22050, 2"})
    @DisplayName("declares the explicitly signaled rate and layout")
    void explicit(String name, String config, int coreChannels, int rate, int channels) throws Exception {
        assertFalse(AudioDecoders.isSupported(Codec.AAC), "core's tests run without an AAC decoder");
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(Rational.timeBaseOf(22050)).sampleRate(22050)
                .layout(ChannelLayout.defaultFor(coreChannels)).skipSamples(1024)
                .codecConfig(HexFormat.of().parseHex(config)).build();
        var refined = AacExtensions.refine(track, new byte[]{0x21, 0x10, 0x05});
        assertEquals(rate, refined.sampleRate(), name);
        assertEquals(channels, refined.layout().orElseThrow().channels(), name);
        assertEquals(1024L * rate / 22050, refined.skipSamples(), name);
        assertEquals(track.timeBase(), refined.timeBase(), name);
    }
}
