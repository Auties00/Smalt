package com.github.auties00.smalt.image.heic.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.nal.NalRecords;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.hevc.internal.HevcDecoderEngine;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Decodes the HEVC payloads of {@code hvc1} items, layered HEVC {@code lhv1} items and HEVC
 * sequence samples with the HEVC decoding engine of this module.
 *
 * <p>A layered item decodes the layers of its target output layer set; its picture is the last one
 * output of the selected layer, or of any layer when none is selected, which is the highest output
 * layer of the item's access unit. An item whose output layer set needs layers the engine refuses (depth, 3D or
 * scalable enhancement layers), or whose base layer is coded outside it, raises
 * {@link MediaException.Unsupported}: the item cannot be reconstructed.
 */
final class HevcItemDecoder extends ItemDecoder {
    /**
     * The engine of the sequence or item being decoded, or {@code null}.
     */
    private HevcDecoderEngine engine;

    /**
     * The configuration record whose parameter sets were fed last, or {@code null}.
     */
    private byte[] configuration;

    /**
     * The target output layer set of the layered item being decoded, or -1 when the payloads are
     * not a layered item and only the base layer is decoded.
     */
    private int outputLayerSet = -1;

    /**
     * The {@code nuh_layer_id} of the layer whose picture a layered item shows, or -1 for the
     * highest output layer.
     */
    private int selectedLayer = -1;

    /**
     * Constructs a decoder.
     *
     * @param limits the bounds checked against every picture
     * @param threads the most pictures decoded concurrently, and the bound of the wavefront rows
     * decoded concurrently; 1 decodes on the calling thread
     */
    HevcItemDecoder(MediaLimits limits, int threads) {
        super(limits, threads);
    }

    /**
     * Decodes a layered HEVC item ({@code lhv1}), after the items it is predicted from.
     *
     * @param configurations the {@code lhvC} configuration record of each payload
     * @param payloads the payloads in decoding order, the item's own payload last
     * @param outputLayerSet the target output layer set ({@code tols})
     * @param layer the {@code nuh_layer_id} of the layer to show ({@code lsel}), or -1 for the
     * highest output layer
     * @return the decoded picture, valid until the next call on this decoder
     * @throws MediaException.Malformed if a payload is corrupt or the layer shows no intact
     * picture
     * @throws MediaException.Unsupported if the item uses a coding tool the engine lacks, needs layers it refuses
     * or codes its base layer outside it
     * @throws MediaException.LimitExceeded if the picture exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    CodedFrame decodeLayered(List<byte[]> configurations, List<byte[]> payloads, int outputLayerSet, int layer)
            throws MediaException, InterruptedException {
        this.outputLayerSet = outputLayerSet;
        this.selectedLayer = layer;
        try {
            return decodeItem(configurations, payloads);
        } finally {
            this.outputLayerSet = -1;
            this.selectedLayer = -1;
        }
    }

    @Override
    void open() {
        close();
        if (outputLayerSet < 0) {
            engine = new HevcDecoderEngine(limits, false, threads);
        } else {
            engine = new HevcDecoderEngine(limits, false, threads, outputLayerSet, false);
        }
        engine.startAnywhere(decodingItem);
        forget();
        configuration = null;
        lengthSize = 4;
    }

    @Override
    CodedFrame next() {
        for (var frame = engine.next(); frame != null; frame = engine.next()) {
            if (outputLayerSet < 0 || selectedLayer < 0 || frame.layerId == selectedLayer) {
                return new HevcTile(frame);
            }
        }
        return null;
    }

    @Override
    void configure(byte[] record) throws MediaException, InterruptedException {
        if (record == null || Arrays.equals(record, configuration)) {
            return;
        }
        NalRecords.Parsed parsed;
        List<byte[]> units;
        if (outputLayerSet < 0) {
            if (!NalRecords.looksLikeHevc(record)) {
                throw new MediaException.Malformed("heic: the hvcC property is not a configuration record");
            }
            parsed = NalRecords.parseHevcStrict(record);
            units = parsed.parameterSets();
        } else {
            parsed = parseLayered(record);
            // the record lists its arrays in any order, while the sequence parameter sets of the
            // layers above the base layer are parsed against the video parameter set
            units = parsed.parameterSets().stream().sorted(Comparator.comparingInt(HevcItemDecoder::feedOrder))
                    .toList();
        }
        engine.beginPacket(Packet.NO_TIMESTAMP, 0);
        for (var unit : units) {
            engine.decodeNal(unit, 0, unit.length);
        }
        throwRefusal();
        configuration = record;
        lengthSize = parsed.lengthSize();
    }

    /**
     * Parses the configuration record of a layered item.
     *
     * @param record the {@code lhvC} record
     * @return the parsed record
     * @throws MediaException.Malformed if the record is not a valid one
     */
    private static NalRecords.Parsed parseLayered(byte[] record) throws MediaException.Malformed {
        if (record.length == 0 || record[0] != 1) {
            throw new MediaException.Malformed("heic: the lhvC property is not a configuration record");
        }
        return NalRecords.parseLayeredHevcStrict(record);
    }

    /**
     * Returns the refusal that decoding a layered item would end in, as far as the video parameter sets of its
     * configuration record show it.
     *
     * @param record the {@code lhvC} record
     * @param outputLayerSet the target output layer set ({@code tols})
     * @return the refusal, or {@code null} when the record shows none
     * @throws MediaException.Malformed if the record or a video parameter set is corrupt
     */
    static MediaException.Unsupported.Feature layerRefusal(byte[] record, int outputLayerSet)
            throws MediaException.Malformed {
        for (var unit : parseLayered(record).parameterSets()) {
            if (feedOrder(unit) == 0) {
                var refusal = HevcDecoderEngine.layerRefusal(unit, outputLayerSet);
                if (refusal != null) {
                    return refusal;
                }
            }
        }
        return null;
    }

    /**
     * {@return the rank of a parameter set NAL unit in decoding order: video, sequence, picture
     * parameter sets, then the other units}
     *
     * @param unit the NAL unit
     */
    private static int feedOrder(byte[] unit) {
        if (unit.length == 0) {
            return 3;
        }
        return switch ((unit[0] >> 1) & 0x3F) {
            case 32 -> 0;
            case 33 -> 1;
            case 34 -> 2;
            default -> 3;
        };
    }

    @Override
    void beginUnit(long pts, long duration) {
        engine.beginPacket(pts, duration);
    }

    @Override
    void decodeNal(byte[] data, int offset, int length) throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        engine.decodeNal(data, offset, length);
        take();
    }

    @Override
    void endUnit() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        engine.endAccessUnit();
        throwRefusal();
    }

    /**
     * Raises the refusal of the layers of the item's output layer set the engine recorded, if any: the item cannot be
     * reconstructed without them, though the engine would go on with fewer layers.
     *
     * @throws MediaException.Unsupported.Feature if the engine refused layers
     */
    private void throwRefusal() throws MediaException.Unsupported.Feature {
        var refusal = engine.takeLayerRefusal();
        if (refusal != null) {
            throw refusal;
        }
    }

    @Override
    void finish(boolean first) throws MediaException, InterruptedException {
        if (first) {
            engine.finishStream();
            endBegun();
        }
        // the pictures in flight are decoded or waited for here, a row of coding tree blocks a unit
        engine.settleAll();
        engine.flush();
    }

    @Override
    void close() {
        if (engine != null) {
            var closing = engine;
            engine = null;
            closing.close();
        }
    }
}
