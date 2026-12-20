package com.github.auties00.smalt.audio.ac3;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.testkit.BuilderVariants;
import com.github.auties00.smalt.testkit.ValueContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The AC-3 and E-AC-3 settings types compare, hash and rebuild by value: every setting takes part in equality,
 * so two encoders or decoders configured alike are recognized as such and a changed setting never goes unseen.
 */
@DisplayName("AC-3 settings as values")
final class Ac3OptionsValueTest {
    /**
     * {@return metadata with every optional field given, so that clearing one is a variant}
     */
    private static Ac3Metadata.Builder metadata() {
        return Ac3Metadata.builder().ltrtCenterMixLevel(Ac3MixLevel.ZERO_DB).ltrtSurroundMixLevel(Ac3MixLevel.MINUS_3_DB)
                .loroCenterMixLevel(Ac3MixLevel.ZERO_DB).loroSurroundMixLevel(Ac3MixLevel.MINUS_3_DB).mixingLevel(100)
                .lfeMixLevel(-5).programScale(-10).externalProgramScale(-20);
    }

    @Test
    @DisplayName("stream metadata takes in every field, cleared fields included")
    void metadataValues() throws Exception {
        var variants = new ArrayList<Ac3Metadata>(BuilderVariants.of(Ac3OptionsValueTest::metadata,
                Ac3Metadata.Builder::build, 15));
        variants.addAll(List.of(metadata().noLtrtCenterMixLevel().build(), metadata().noLtrtSurroundMixLevel().build(),
                metadata().noLoroCenterMixLevel().build(), metadata().noLoroSurroundMixLevel().build(),
                metadata().noMixingLevel().build(), metadata().noLfeMixLevel().build(),
                metadata().noProgramScale().build(), metadata().noExternalProgramScale().build()));
        ValueContract.check(() -> metadata().build(), variants);
        assertEquals(metadata().build(), metadata().build().toBuilder().build());
    }

    @Test
    @DisplayName("decoder options take in every setting")
    void decoderValues() throws Exception {
        var variants = new ArrayList<Ac3DecoderOptions>(BuilderVariants.of(() -> Ac3DecoderOptions.defaults().toBuilder(),
                Ac3DecoderOptions.Builder::build, 8));
        variants.add(Ac3DecoderOptions.defaults().toBuilder().limits(MediaLimits.defaults().toBuilder().maxFrames(7)
                .build()).build());
        variants.add(Ac3DecoderOptions.defaults().toBuilder().objectLayout(ChannelLayout.SURROUND_7_1).build());
        ValueContract.check(Ac3DecoderOptions::defaults, variants);
        assertEquals(Ac3DecoderOptions.stereo(), Ac3DecoderOptions.stereo().toBuilder().build());
    }

    @Test
    @DisplayName("AC-3 encoder options take in every setting")
    void ac3EncoderValues() throws Exception {
        var variants = new ArrayList<Ac3EncoderOptions>(BuilderVariants.of(() -> Ac3EncoderOptions.defaults().toBuilder(),
                Ac3EncoderOptions.Builder::build, 4));
        variants.add(Ac3EncoderOptions.defaults().toBuilder().format(44_100, ChannelLayout.STEREO).build());
        variants.add(Ac3EncoderOptions.defaults().toBuilder().format(48_000, ChannelLayout.SURROUND_5_1).build());
        variants.add(Ac3EncoderOptions.defaults().toBuilder().metadata(metadata().build()).build());
        ValueContract.check(Ac3EncoderOptions::defaults, variants);
    }

    @Test
    @DisplayName("E-AC-3 encoder options take in every setting")
    void eac3EncoderValues() throws Exception {
        var variants = new ArrayList<Eac3EncoderOptions>(BuilderVariants.of(
                () -> Eac3EncoderOptions.of(48_000, ChannelLayout.SURROUND_5_1).toBuilder(),
                Eac3EncoderOptions.Builder::build, 8));
        variants.add(Eac3EncoderOptions.of(48_000, ChannelLayout.SURROUND_5_1).toBuilder()
                .format(44_100, ChannelLayout.SURROUND_5_1).build());
        variants.add(Eac3EncoderOptions.of(48_000, ChannelLayout.SURROUND_5_1).toBuilder()
                .metadata(metadata().build()).build());
        ValueContract.check(() -> Eac3EncoderOptions.of(48_000, ChannelLayout.SURROUND_5_1), variants);
    }
}
