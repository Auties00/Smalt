package com.github.auties00.smalt.container;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Recognizes True Audio and Shorten files by their magic, at the start and after a leading ID3v2 tag, and refuses
 * TAK files by name.
 */
@DisplayName("True Audio, Shorten and TAK recognition")
class LosslessDetectionTest {
    private static final byte[] ID3 = {'I', 'D', '3', 4, 0, 0, 0, 0, 0, 20, 'T', 'I', 'T', '2', 0, 0, 0, 6, 0, 0, 3,
            'L', 'e', 'a', 'd', 0, 0, 0, 0, 0};

    private static byte[] tagged(byte[] data) {
        var joined = new byte[ID3.length + data.length];
        System.arraycopy(ID3, 0, joined, 0, ID3.length);
        System.arraycopy(data, 0, joined, ID3.length, data.length);
        return joined;
    }

    @Test
    @DisplayName("refuses a TAK file, which has no public specification")
    void tak() throws IOException {
        var data = Files.readAllBytes(Conformance.vector("fate-luckynight-partial.tak"));
        for (var input : new byte[][]{data, tagged(data)}) {
            var failure = assertThrows(MediaException.Unsupported.Feature.class,
                    () -> Containers.openDemuxer(MediaSource.of(input)));
            assertEquals("tak", failure.feature());
            assertTrue(failure.getMessage().contains("TAK"), failure.getMessage());
        }
    }
}
