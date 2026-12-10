package com.github.auties00.smalt.audio.aac.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Parses hand-built AAC Low Complexity {@code individual_channel_stream}s that signal the tools of the other object
 * types, AAC Main or long term prediction data and SSR gain control data, which Low Complexity rejects.
 */
class ObjectTypeSyntaxTest {
    /** The table index of 48 kHz. */
    private static final int RATE_48000 = 3;

    static ChannelStream stream() {
        return new ChannelStream(1024, RATE_48000, AacKernels.scalar());
    }

    static AacBitReader reader(Consumer<MsbBitWriter> body) {
        var writer = new MsbBitWriter();
        body.accept(writer);
        writer.write(0x5A, 8);
        return new AacBitReader(writer.toByteArray());
    }

    /** Writes a long-window {@code ics_info} up to and excluding {@code predictor_data_present}. */
    static void longInfo(MsbBitWriter writer, int maxBands) {
        writer.write(0, 1);
        writer.write(ChannelStream.ONLY_LONG_SEQUENCE, 2);
        writer.write(0, 1);
        writer.write(maxBands, 6);
    }

    @Test
    @DisplayName("predictor_data_present is rejected")
    void prediction() {
        var reader = reader(writer -> {
            longInfo(writer, 0);
            writer.write(1, 1);
        });
        assertThrows(MediaException.Malformed.class, () -> stream().readInfo(reader));
    }

    @Test
    @DisplayName("gain control data is rejected")
    void gainControl() {
        var reader = reader(writer -> {
            writer.write(90, 8);
            longInfo(writer, 0);
            writer.write(0, 1);
            writer.write(0, 1);
            writer.write(0, 1);
            writer.write(1, 1);
            writer.write(0, 2);
        });
        assertThrows(MediaException.Malformed.class, () -> stream().parse(reader, false, false));
    }
}
