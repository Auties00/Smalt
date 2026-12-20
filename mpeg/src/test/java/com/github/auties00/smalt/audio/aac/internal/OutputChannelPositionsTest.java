package com.github.auties00.smalt.audio.aac.internal;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The speakers of the output channel positions a USAC configuration lists (ISO/IEC 23091-3 Table 7, which
 * ISO/IEC 23003-3 refers to for {@code bsOutputChannelPos}), and the order in which they are delivered.
 */
@DisplayName("AAC output channel positions")
final class OutputChannelPositionsTest {
    /**
     * The speaker of each position from 0 to 29, in the order of the table.
     */
    private static final Speaker[] TABLE = {Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER,
            Speaker.LOW_FREQUENCY, Speaker.BACK_LEFT, Speaker.BACK_RIGHT, Speaker.FRONT_LEFT_OF_CENTER,
            Speaker.FRONT_RIGHT_OF_CENTER, Speaker.BACK_LEFT, Speaker.BACK_RIGHT, Speaker.BACK_CENTER,
            Speaker.SURROUND_DIRECT_LEFT, Speaker.SURROUND_DIRECT_RIGHT, Speaker.SIDE_LEFT, Speaker.SIDE_RIGHT,
            Speaker.WIDE_LEFT, Speaker.WIDE_RIGHT, Speaker.TOP_FRONT_LEFT, Speaker.TOP_FRONT_RIGHT,
            Speaker.TOP_FRONT_CENTER, Speaker.TOP_BACK_LEFT, Speaker.TOP_BACK_RIGHT, Speaker.TOP_BACK_CENTER,
            Speaker.TOP_SIDE_LEFT, Speaker.TOP_SIDE_RIGHT, Speaker.TOP_CENTER, Speaker.LOW_FREQUENCY_2,
            Speaker.BOTTOM_FRONT_LEFT, Speaker.BOTTOM_FRONT_RIGHT, Speaker.BOTTOM_FRONT_CENTER};

    @Test
    @DisplayName("each position names its speaker of the table, one at a time")
    void table() {
        for (var position = 0; position < TABLE.length; position++) {
            assertEquals(TABLE[position], OutputChannelPositions.speakers(new int[]{position})[0],
                    "position " + position);
        }
        assertEquals(Speaker.UNKNOWN, OutputChannelPositions.speakers(new int[]{30})[0], "a reserved position");
        assertEquals(Speaker.UNKNOWN, OutputChannelPositions.speakers(new int[]{-1})[0]);
    }

    @Test
    @DisplayName("the surrounds are side speakers when the rear surrounds are present, back speakers otherwise")
    void surrounds() {
        assertArrayEquals(new Speaker[]{Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT, Speaker.BACK_LEFT, Speaker.BACK_RIGHT},
                OutputChannelPositions.speakers(new int[]{0, 1, 4, 5}));
        assertArrayEquals(new Speaker[]{Speaker.SIDE_LEFT, Speaker.SIDE_RIGHT, Speaker.BACK_LEFT, Speaker.BACK_RIGHT},
                OutputChannelPositions.speakers(new int[]{4, 5, 8, 9}));
        assertArrayEquals(new Speaker[]{Speaker.SIDE_LEFT, Speaker.BACK_RIGHT},
                OutputChannelPositions.speakers(new int[]{4, 9}));
    }

    @Test
    @DisplayName("a speaker named twice is unknown the second time, and unknown positions may repeat")
    void duplicates() {
        assertArrayEquals(new Speaker[]{Speaker.FRONT_LEFT, Speaker.UNKNOWN, Speaker.UNKNOWN, Speaker.UNKNOWN},
                OutputChannelPositions.speakers(new int[]{0, 0, 40, 41}));
        // the side speakers of positions 4 and 13 collide once rear surrounds are present
        assertArrayEquals(new Speaker[]{Speaker.SIDE_LEFT, Speaker.UNKNOWN, Speaker.BACK_LEFT},
                OutputChannelPositions.speakers(new int[]{4, 13, 8}));
    }

    @Test
    @DisplayName("the channels are delivered in the order of the speakers, as WAVE files lay them out")
    void order() {
        var speakers = OutputChannelPositions.speakers(new int[]{2, 3, 0, 1, 8, 9});
        var order = OutputChannelPositions.waveOrder(speakers);
        assertArrayEquals(new int[]{2, 3, 0, 1, 4, 5}, order);
        assertEquals(new ChannelLayout(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER,
                Speaker.LOW_FREQUENCY, Speaker.BACK_LEFT, Speaker.BACK_RIGHT)),
                OutputChannelPositions.layout(speakers, order));
    }
}
