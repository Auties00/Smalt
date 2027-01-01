package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;

/**
 * The streams a format stores with other bytes than those of the packets, so that only their content can be compared.
 */
final class Transformed {
    private Transformed() {
        throw new AssertionError();
    }

    /** {@return whether a container stores other bytes than the packets of a codec} */
    static boolean is(OutputContainer container, Codec codec) {
        return switch (codec) {
            // ISO/IEC 13818-1: start codes, parameter sets and delimiters in band, ADTS headers, control headers
            // and the headers of MPEG-4 Part 2 before every key frame
            case H264, HEVC, VVC, AV1, OPUS, MPEG4_PART2 -> container.format() == ContainerFormat.MPEG_TS;
            // ISO/IEC 14496-3 1.A.3.2: a header before every frame, which a WAV keeps
            case AAC -> container.format() == ContainerFormat.MPEG_TS || container.format() == ContainerFormat.ADTS
                    || container.format() == ContainerFormat.WAV;
            // ISO/IEC 14496-30 boxes, 3GPP TS 26.245 samples: ffprobe shows a cue in another form
            case WEBVTT -> true;
            // the caption distribution packets that a c708 track wraps them in (SMPTE ST 334-2)
            case CEA_708 -> container.format() == ContainerFormat.MP4;
            default -> false;
        };
    }
}
