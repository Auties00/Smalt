package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.aac.internal.AacBitReader;
import com.github.auties00.smalt.audio.aac.internal.AacKernels;
import com.github.auties00.smalt.audio.aac.internal.AudioSpecificConfig;
import com.github.auties00.smalt.audio.aac.internal.ChannelStream;
import com.github.auties00.smalt.audio.aac.internal.Codebooks;

import com.github.auties00.smalt.exception.MediaException;
import java.util.List;

/**
 * Counts the coding tools an encoded stream uses by parsing its raw data blocks with the decoder's channel stream
 * parser: the bands coded by perceptual noise substitution and intensity stereo. Parses the raw data blocks of AAC
 * Low Complexity.
 */
final class BandCensus {

    int frames;
    int codedBands;
    int noiseBands;
    int intensityBands;
    final int[] intensityPerBand = new int[64];
    int shortFrames;

    private final ChannelStream left;
    private final ChannelStream right;

    private BandCensus(AudioSpecificConfig config) {
        left = new ChannelStream(config.frameLength(), config.tableIndex(), AacKernels.INSTANCE);
        right = new ChannelStream(config.frameLength(), config.tableIndex(), AacKernels.INSTANCE);
    }

    /** Parses every frame of a stream. */
    static BandCensus of(byte[] config, List<byte[]> frames) throws MediaException.Malformed,
            MediaException.Unsupported.Feature {
        var census = new BandCensus(AudioSpecificConfig.parse(config));
        for (var frame : frames) {
            census.parse(frame);
        }
        return census;
    }

    private void parse(byte[] frame) throws MediaException.Malformed {
        frames++;
        var reader = new AacBitReader(frame);
        while (true) {
            var type = reader.read(3);
            switch (type) {
                case 0, 1, 3 -> element(reader, type);
                case 4 -> {
                    reader.read(4);
                    var align = reader.readFlag();
                    var count = reader.read(8);
                    if (count == 255) {
                        count += reader.read(8);
                    }
                    if (align) {
                        reader.alignToByte();
                    }
                    reader.skip(8L * count);
                }
                case 6 -> {
                    var count = reader.read(4);
                    if (count == 15) {
                        count += reader.read(8) - 1;
                    }
                    reader.skip(8L * count);
                }
                case 7 -> {
                    return;
                }
                default -> throw new IllegalStateException("unexpected element " + type);
            }
        }
    }

    private void element(AacBitReader reader, int type) throws MediaException.Malformed {
        reader.read(4);
        if (type != 1) {
            left.parse(reader, false, false);
            count(left);
            return;
        }
        var common = reader.readFlag();
        if (common) {
            left.readInfo(reader);
            right.copyInfo(left);
            var mode = reader.read(2);
            if (mode == 1) {
                reader.skip((long) left.groupCount() * left.maxBands());
            }
        }
        left.parse(reader, common, false);
        right.parse(reader, common, true);
        count(left);
        count(right);
    }

    private void count(ChannelStream stream) {
        if (stream.windowSequence() == ChannelStream.EIGHT_SHORT_SEQUENCE) {
            shortFrames++;
        }
        for (var group = 0; group < stream.groupCount(); group++) {
            for (var band = 0; band < stream.maxBands(); band++) {
                var type = stream.bandType(group * ChannelStream.MAX_BANDS + band);
                if (type == Codebooks.NOISE_HCB) {
                    noiseBands++;
                } else if (type == Codebooks.INTENSITY_HCB || type == Codebooks.INTENSITY_HCB2) {
                    intensityBands++;
                    intensityPerBand[band]++;
                } else if (type != Codebooks.ZERO_HCB) {
                    codedBands++;
                }
            }
        }
    }
}
