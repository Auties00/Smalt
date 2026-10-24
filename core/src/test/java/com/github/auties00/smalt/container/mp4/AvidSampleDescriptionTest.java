package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.internal.codec.CodecConfigs;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks the extensions of Avid's QuickTime sample descriptions of DNxHD ({@code ACLR},
 * {@code APRG}, {@code ARES}, {@code AALP}, {@code ADHR}) that the demuxers keep in a DNxHD track
 * configuration after its sample entry type.
 */
@DisplayName("Avid sample description extensions")
class AvidSampleDescriptionTest {
    /** The AALP atom Avid writes for 8-bit samples stored after the video. */
    static final byte[] AALP = atom("AALP", "AALP0001", 1, "AUA8", 0);

    /** An ACLR atom of video range. */
    static final byte[] ACLR = atom("ACLR", "ACLR0001", 1, null, 0);

    static byte[] atom(String type, String tag, int value, String fourCc, int last) {
        var size = 8 + tag.length() + 4 + 4 + (fourCc == null ? 0 : 4);
        var atom = new byte[size];
        atom[3] = (byte) size;
        System.arraycopy(type.getBytes(StandardCharsets.US_ASCII), 0, atom, 4, 4);
        System.arraycopy(tag.getBytes(StandardCharsets.US_ASCII), 0, atom, 8, tag.length());
        atom[8 + tag.length() + 3] = (byte) value;
        if (fourCc != null) {
            System.arraycopy(fourCc.getBytes(StandardCharsets.US_ASCII), 0, atom, 8 + tag.length() + 4, 4);
        }
        atom[size - 1] = (byte) last;
        return atom;
    }

    static byte[] config(byte[]... atoms) {
        var config = "AVdh".getBytes(StandardCharsets.US_ASCII);
        for (var atom : atoms) {
            var grown = Arrays.copyOf(config, config.length + atom.length);
            System.arraycopy(atom, 0, grown, config.length, atom.length);
            config = grown;
        }
        return config;
    }

    @Test
    @DisplayName("keeps only the Avid atoms of a sample description, stopping at the first that does not fit")
    void extensionsOfDescription() {
        var pasp = atom("pasp", "", 1, "\0\0\0\1", 0);
        var data = Arrays.copyOf(ACLR, ACLR.length + pasp.length + AALP.length + 6);
        System.arraycopy(pasp, 0, data, ACLR.length, pasp.length);
        System.arraycopy(AALP, 0, data, ACLR.length + pasp.length, AALP.length);
        data[data.length - 3] = 99;
        var kept = CodecConfigs.avidExtensions(data, 0, data.length);
        assertArrayEquals(Arrays.copyOfRange(config(ACLR, AALP), 4, 4 + ACLR.length + AALP.length), kept);
        assertEquals(0x41566468, CodecConfigs.quickTimeVisualType(false, config(AALP), null));
        // a ProRes configuration is the type alone; anything longer is ignored for the frame's type
        var prores = Arrays.copyOf("ap4h".getBytes(StandardCharsets.US_ASCII), 8);
        assertEquals(0x6170636E, CodecConfigs.quickTimeVisualType(true, prores, null));
        assertEquals(0x61703468, CodecConfigs.quickTimeVisualType(true, Arrays.copyOf(prores, 4), null));
    }
}
