package com.github.auties00.smalt.image.jxl.internal.encode;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.jxl.internal.frame.Splines;
import com.github.auties00.smalt.image.jxl.internal.header.BitDepth;
import com.github.auties00.smalt.image.jxl.internal.header.ColorEncoding;
import com.github.auties00.smalt.image.jxl.internal.header.ExtraChannelInfo;
import com.github.auties00.smalt.image.jxl.internal.header.ImageHeader;
import com.github.auties00.smalt.image.jxl.internal.header.UpsamplingWeights;
import com.github.auties00.smalt.image.jxl.internal.modular.ForwardTransforms;
import com.github.auties00.smalt.image.jxl.internal.modular.ModularChannel;
import com.github.auties00.smalt.image.jxl.internal.modular.ModularEncoder;
import com.github.auties00.smalt.image.jxl.internal.vardct.VarDctEncoder;

import com.github.auties00.smalt.image.jxl.internal.frame.Splines;
import com.github.auties00.smalt.image.jxl.internal.modular.ForwardTransforms;

import com.github.auties00.smalt.internal.function.CheckedConsumer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Encodes images to JPEG XL codestreams.
 */
public final class JxlImageEncoder {
    private static final long FLAG_NOISE = 0x1;

    private static final long FLAG_PATCHES = 0x2;

    private static final long FLAG_SPLINES = 0x10;

    /** The base-2 logarithm of the 256-sample groups of the frames this encoder squeezes. */
    private static final int GROUP_SHIFT = 8;

    private JxlImageEncoder() {
        throw new AssertionError();
    }

    /**
     * The samples and description of an image to encode.
     *
     * @param width the image width in pixels
     * @param height the image height in pixels
     * @param color the color planes, 1 (gray) or 3 (RGB or CMY of a CMYK image), row-major integer samples, or
     * binary32 bit patterns when the depth is floating point
     * @param depth the sample depth of the color planes
     * @param extra the extra channel planes, at full size
     * @param extraInfo the description of each extra channel
     * @param colorEncoding the color encoding written to the header
     * @param icc the ICC profile when the encoding asks for one, or {@code null}
     * @param orientation the EXIF orientation, from 1 to 8
     */
    public record Source(int width, int height, List<int[]> color, BitDepth depth, List<int[]> extra,
                         List<ExtraChannelInfo> extraInfo, ColorEncoding colorEncoding, byte[] icc,
                         int orientation) {
    }

    /**
     * Builds the image header of a source.
     *
     * @param s the source
     * @param xyb whether the frames are XYB-encoded
     * @param animation the animation header, or {@code null} for a still image
     * @param tone the tone mapping
     * @return the header
     */
    public static ImageHeader header(Source s, boolean xyb, ImageHeader.Animation animation,
                                     ImageHeader.ToneMapping tone) {
        // XYB color channels are not coded as modular samples, so only the extra channels count then.
        var modular16 = xyb || (!s.depth().floatSample() && s.depth().bitsPerSample() <= 12);
        for (var e : s.extraInfo()) {
            modular16 &= !e.bitDepth().floatSample() && e.bitDepth().bitsPerSample() <= 12;
        }
        return new ImageHeader(s.width(), s.height(), s.orientation(), 0, 0, 0, 0, animation, s.depth(), modular16,
                s.extraInfo(), xyb, s.colorEncoding(), tone, ImageHeader.OpsinInverse.DEFAULT,
                UpsamplingWeights.UP2, UpsamplingWeights.UP4, UpsamplingWeights.UP8);
    }

    /**
     * Writes the codestream signature, the image header and the ICC profile, byte-aligned.
     *
     * @param out the output
     * @param s the source
     * @param header the image header
     * @throws InterruptedException if the thread is interrupted
     */
    public static void writeHeaders(JxlBitWriter out, Source s, ImageHeader header) throws InterruptedException {
        HeaderWriter.writeImageHeader(out, header);
        if (header.colorEncoding().wantIcc()) {
            IccWriter.write(out, s.icc());
        }
        out.zeroPadToByte();
    }

    /**
     * How a frame codes its samples.
     *
     * @param lossless whether the color channels are coded losslessly, as a modular image
     * @param distance the Butteraugli distance target of lossy coding, above 0
     * @param effort the effort, from 1 to 10
     * @param progressive whether the frame is coded in passes that a decoder can show at a lower resolution
     * first: VarDCT coefficients split by frequency, or squeezed modular channels split by resolution
     * @param modular whether lossy coding writes a squeezed, quantized modular XYB frame rather than a VarDCT one
     * @param alphaDistance the distance of the alpha channels, 0 for lossless alpha
     * @param noise the quantized photon noise table, or {@code null} for no noise; lossy coding only
     * @param splines the splines drawn on the frame, possibly none; lossy coding only
     * @param patches whether repeated content is coded once as patches
     */
    public record Coding(boolean lossless, float distance, int effort, boolean progressive, boolean modular,
                         float alphaDistance, int[] noise, List<SplineWriter.Spec> splines, boolean patches) {
        /**
         * Returns plain coding: one pass, lossless alpha, no noise, splines or patches.
         *
         * @param lossless whether the color channels are coded losslessly
         * @param distance the distance of lossy coding
         * @param effort the encoder effort, trading speed for size
         * @return the coding
         */
        public static Coding plain(boolean lossless, float distance, int effort) {
            return new Coding(lossless, distance, effort, false, false, 0, null, List.of(), false);
        }
    }

    /**
     * Encodes a lossless frame of a source.
     *
     * @param out the codestream, byte-aligned after the headers
     * @param s the source
     * @param header the image header
     * @param frame the frame fields; encoding, filters and group size are set here
     * @param effort the effort, from 1 to 10
     * @throws InterruptedException if the thread is interrupted
     */
    public static void writeLosslessFrame(JxlBitWriter out, Source s, ImageHeader header, HeaderWriter.Frame frame,
                                          int effort) throws InterruptedException {
        writeFrame(out, s, header, frame, Coding.plain(true, 1, effort));
    }

    /**
     * Encodes a lossy VarDCT frame of a source in XYB; extra channels are coded losslessly.
     *
     * @param out the codestream, byte-aligned after the headers
     * @param s the source
     * @param header the image header, XYB-encoded
     * @param frame the frame fields; encoding and filters are set here
     * @param distance the Butteraugli distance target, above 0
     * @param effort the effort, from 1 to 10
     * @throws InterruptedException if the thread is interrupted
     */
    public static void writeLossyFrame(JxlBitWriter out, Source s, ImageHeader header, HeaderWriter.Frame frame,
                                       float distance, int effort) throws InterruptedException {
        writeFrame(out, s, header, frame, Coding.plain(false, distance, effort));
    }

    /**
     * Encodes a frame of a source, preceded by the reference frame of its patches when it has some.
     *
     * @param out the codestream, byte-aligned after the headers or the previous frame
     * @param s the source
     * @param header the image header, XYB-encoded exactly when the coding is lossy
     * @param frame the frame fields; encoding, flags, passes, filters and group size are set here
     * @param coding how the samples are coded
     * @throws InterruptedException if the thread is interrupted
     */
    public static void writeFrame(JxlBitWriter out, Source s, ImageHeader header, HeaderWriter.Frame frame,
                                  Coding coding) throws InterruptedException {
        PatchDictionary patches = null;
        if (coding.patches() && frame.frameType == 0) {
            patches = PatchDictionary.find(s);
            if (patches != null) {
                writePatchFrame(out, patches.atlas(s), header, coding.effort());
                s = patches.cleared(s);
                frame.flags |= FLAG_PATCHES;
            }
        }
        if (coding.lossless()) {
            if (!coding.progressive() && !lossyAlpha(s, coding)) {
                var dictionary = patches;
                writeModularPlanes(out, s.color(), s.extra(), s, header, frame, coding.effort(), w -> {
                    if (dictionary != null) {
                        dictionary.write(header.extraChannels().size(), w);
                    }
                    w.writeBool(true);
                });
            } else {
                writeSqueezed(out, s, header, frame, coding, patches, false);
            }
        } else if (coding.modular()) {
            writeSqueezed(out, s, header, frame, coding, patches, true);
        } else {
            writeVarDct(out, s, header, frame, coding, patches);
        }
    }

    private static boolean lossyAlpha(Source s, Coding coding) {
        if (coding.alphaDistance() <= 0) {
            return false;
        }
        for (var info : s.extraInfo()) {
            if (info.isAlpha() && !info.bitDepth().floatSample()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes the reference-only frame the patches of the next frame copy from, saved before the color transform
     * in {@link PatchDictionary#SLOT}: losslessly, as integer XYB samples in an XYB image.
     */
    private static void writePatchFrame(JxlBitWriter out, Source atlas, ImageHeader header, int effort)
            throws InterruptedException {
        var frame = new HeaderWriter.Frame();
        frame.frameType = 2;
        frame.haveCrop = true;
        frame.width = atlas.width();
        frame.height = atlas.height();
        frame.saveAsReference = PatchDictionary.SLOT;
        frame.saveBeforeCt = true;
        if (!header.xybEncoded()) {
            writeModularPlanes(out, atlas.color(), atlas.extra(), atlas, header, frame, effort,
                    w -> w.writeBool(true));
            return;
        }
        var xyb = XybConverter.convert(atlas, header.toneMapping().intensityTarget());
        var stride = (atlas.width() + 7) / 8 * 8;
        var color = List.of(SqueezeQuantizer.xybChannels(xyb, stride, atlas.width(), atlas.height()));
        writeModularPlanes(out, color, atlas.extra(), atlas, header, frame, effort, JxlImageEncoder::writeXybDequant);
    }

    private static void writeXybDequant(JxlBitWriter w) {
        w.writeBool(false);
        for (var v : SqueezeQuantizer.XYB_DEQUANT) {
            w.writeF16(v);
        }
    }

    /**
     * Codes planes losslessly as a modular frame, with the transforms chosen per group.
     */
    private static void writeModularPlanes(JxlBitWriter out, List<int[]> color, List<int[]> extra, Source s,
                                           ImageHeader header, HeaderWriter.Frame frame, int effort,
                                           CheckedConsumer<JxlBitWriter, InterruptedException> lfGlobalPrefix)
            throws InterruptedException {
        var channels = new ArrayList<ModularChannel>();
        var width = s.width();
        var height = s.height();
        for (var plane : color) {
            channels.add(channel(plane, width, height));
        }
        for (var plane : extra) {
            channels.add(channel(plane, width, height));
        }
        frame.modular = true;
        frame.gaborish = false;
        frame.epfIterations = 0;
        frame.groupSizeShift = 1;
        var sections = ModularFrameEncoder.encode(channels, color.size(), bitDepth(header), effort,
                frame.groupSizeShift, lfGlobalPrefix);
        var groupDim = 128 << frame.groupSizeShift;
        var numGroups = ModularFrameEncoder.ceilDiv(width, groupDim) * ModularFrameEncoder.ceilDiv(height, groupDim);
        CodestreamWriter.writeFrame(out, frame, header, sections, numGroups, 1);
    }

    private static int bitDepth(ImageHeader header) {
        var bitDepth = header.xybEncoded() ? 12 : header.bitDepth().bitsPerSample();
        for (var e : header.extraChannels()) {
            bitDepth = Math.max(bitDepth, e.bitDepth().bitsPerSample());
        }
        return bitDepth;
    }

    /**
     * Codes a frame as a squeezed modular image: losslessly, or as quantized XYB samples, with lossy alpha when
     * the coding asks for it.
     */
    private static void writeSqueezed(JxlBitWriter out, Source s, ImageHeader header, HeaderWriter.Frame frame,
                                      Coding coding, PatchDictionary patches, boolean xyb) throws InterruptedException {
        var width = s.width();
        var height = s.height();
        var channels = new ArrayList<ModularChannel>();
        Splines splines = null;
        int colorCount;
        if (xyb) {
            var planes = XybConverter.convert(s, header.toneMapping().intensityTarget());
            var stride = (width + 7) / 8 * 8;
            if (!coding.splines().isEmpty()) {
                splines = SplineWriter.quantize(coding.splines(), 0.0f, 1.0f);
                SplineWriter.subtract(splines, planes, stride, width, height, 0.0f, 1.0f);
            }
            for (var plane : SqueezeQuantizer.xybChannels(planes, stride, width, height)) {
                channels.add(channel(plane, width, height));
            }
            colorCount = 3;
        } else {
            for (var plane : s.color()) {
                channels.add(channel(plane, width, height));
            }
            colorCount = s.color().size();
        }
        for (var plane : s.extra()) {
            channels.add(channel(plane, width, height));
        }
        var bitDepth = bitDepth(header);
        var global = new ModularEncoder.Stream(0, channels);
        global.bitDepth(bitDepth);
        if (!xyb && colorCount == 3) {
            ForwardTransforms.searchRct(global, 0, ModularFrameEncoder.rctTries(coding.effort()));
        }
        var origin = ForwardTransforms.squeeze(global, GROUP_SHIFT);
        var distance = new float[channels.size()];
        var maxValue = new int[channels.size()];
        for (var c = 0; c < colorCount; c++) {
            distance[c] = xyb ? coding.distance() : 0;
        }
        for (var i = 0; i < s.extraInfo().size(); i++) {
            var info = s.extraInfo().get(i);
            var floatSample = info.bitDepth().floatSample();
            distance[colorCount + i] = info.isAlpha() && !floatSample ? coding.alphaDistance() : 0;
            maxValue[colorCount + i] = floatSample ? 0 : (int) ((1L << info.bitDepth().bitsPerSample()) - 1);
        }
        SqueezeQuantizer.quantize(global, origin, xyb ? 3 : 0, distance, maxValue);
        var passes = coding.progressive() ? FramePasses.PROGRESSIVE : FramePasses.SINGLE;
        frame.modular = true;
        frame.gaborish = false;
        frame.epfIterations = 0;
        frame.groupSizeShift = 1;
        passes.apply(frame);
        flagFeatures(frame, splines, coding);
        var groupDim = 128 << frame.groupSizeShift;
        var split = ModularSections.split(global, width, height, groupDim, passes, bitDepth);
        var streams = split.streams();
        var encoder = ModularEncoder.encode(streams,
                List.of(ModularFrameEncoder.treeSettings(coding.effort(), streams.size(), 0)),
                EntropyEncoder.Params.forEffort(coding.effort(), true));
        var numGroups = ModularFrameEncoder.ceilDiv(width, groupDim) * ModularFrameEncoder.ceilDiv(height, groupDim);
        var lfDim = groupDim * 8;
        var numLf = ModularFrameEncoder.ceilDiv(width, lfDim) * ModularFrameEncoder.ceilDiv(height, lfDim);
        var sections = new ArrayList<JxlBitWriter>();
        var lfGlobal = new JxlBitWriter(4096);
        writeFeatures(lfGlobal, header, patches, splines, frame, coding);
        if (xyb) {
            writeXybDequant(lfGlobal);
        } else {
            lfGlobal.writeBool(true);
        }
        encoder.writeGlobal(lfGlobal);
        encoder.writeStream(split.global(), lfGlobal);
        sections.add(lfGlobal);
        for (var i = 0; i < numLf; i++) {
            var w = new JxlBitWriter(1024);
            split.writeLfGroup(encoder, i, w);
            sections.add(w);
        }
        sections.add(new JxlBitWriter(16));
        for (var p = 0; p < passes.count(); p++) {
            for (var g = 0; g < numGroups; g++) {
                var w = new JxlBitWriter(1024);
                split.writePassGroup(encoder, p, g, w);
                sections.add(w);
            }
        }
        CodestreamWriter.writeFrame(out, frame, header, sections, numGroups, passes.count());
    }

    private static void flagFeatures(HeaderWriter.Frame frame, Splines splines, Coding coding) {
        if (splines != null) {
            frame.flags |= FLAG_SPLINES;
        }
        if (coding.noise() != null && !coding.lossless()) {
            frame.flags |= FLAG_NOISE;
        }
    }

    /**
     * Writes the patches, splines and noise parameters the frame flags announce, in LF global order.
     */
    private static void writeFeatures(JxlBitWriter w, ImageHeader header, PatchDictionary patches, Splines splines,
                                      HeaderWriter.Frame frame, Coding coding) throws InterruptedException {
        if (patches != null) {
            patches.write(header.extraChannels().size(), w);
        }
        if (splines != null) {
            SplineWriter.write(splines, w);
        }
        if ((frame.flags & FLAG_NOISE) != 0) {
            PhotonNoise.write(coding.noise(), w);
        }
    }

    /**
     * Codes a frame as a VarDCT frame in XYB; the extra channels are coded as modular channels of the same frame.
     */
    private static void writeVarDct(JxlBitWriter out, Source s, ImageHeader header, HeaderWriter.Frame frame,
                                    Coding coding, PatchDictionary patches) throws InterruptedException {
        var width = s.width();
        var height = s.height();
        var distance = coding.distance();
        var effort = coding.effort();
        var xyb = XybConverter.convert(s, header.toneMapping().intensityTarget());
        Splines splines = null;
        if (!coding.splines().isEmpty()) {
            // An XYB VarDCT frame of this encoder keeps the default color correlation: X from Y 0, B from Y 1.
            splines = SplineWriter.quantize(coding.splines(), 0.0f, 1.0f);
            SplineWriter.subtract(splines, xyb, (width + 7) / 8 * 8, width, height, 0.0f, 1.0f);
        }
        var gaborish = effort >= 5 && distance > 0.5f;
        var vd = VarDctEncoder.fromXyb(xyb, width, height, distance, effort, gaborish);
        var passes = coding.progressive() ? FramePasses.PROGRESSIVE : FramePasses.SINGLE;
        var streams = new ArrayList<ModularEncoder.Stream>();
        var settings = new ArrayList<ModularEncoder.TreeSettings>();
        var numLf = vd.numLfGroups();
        var firstGroupStream = 1 + 3 * numLf + 17;
        ModularFrameEncoder.Prepared extra = null;
        ModularSections squeezed = null;
        var bitDepth = 1;
        for (var e : header.extraChannels()) {
            bitDepth = Math.max(bitDepth, e.bitDepth().bitsPerSample());
        }
        if (!s.extra().isEmpty()) {
            var channels = new ArrayList<ModularChannel>();
            for (var plane : s.extra()) {
                channels.add(channel(plane, width, height));
            }
            if (!coding.progressive() && !lossyAlpha(s, coding)) {
                extra = ModularFrameEncoder.prepare(channels, 0, bitDepth, effort, 256, numLf);
                streams.addAll(extra.streams());
            } else {
                var global = new ModularEncoder.Stream(0, channels);
                global.bitDepth(bitDepth);
                if (lossyAlpha(s, coding)) {
                    var origin = ForwardTransforms.squeeze(global, GROUP_SHIFT);
                    var distances = new float[channels.size()];
                    var maxValue = new int[channels.size()];
                    for (var i = 0; i < channels.size(); i++) {
                        var info = s.extraInfo().get(i);
                        var floatSample = info.bitDepth().floatSample();
                        distances[i] = info.isAlpha() && !floatSample ? coding.alphaDistance() : 0;
                        maxValue[i] = floatSample ? 0 : (int) ((1L << info.bitDepth().bitsPerSample()) - 1);
                    }
                    SqueezeQuantizer.quantize(global, origin, 0, distances, maxValue);
                } else {
                    // The global palettes single-pass coding also tries; the groups get no transforms of their own.
                    ForwardTransforms.tryPalettes(global, bitDepth, 1 << 10, effort >= 2 ? 95 : 0, effort >= 8);
                }
                squeezed = ModularSections.split(global, width, height, 256, passes, bitDepth);
                streams.addAll(squeezed.streams());
            }
            settings.add(ModularFrameEncoder.treeSettings(effort, 30, 0));
        }
        streams.addAll(vd.modularStreams());
        for (var range : vd.treeSettings(effort, false)) {
            if (squeezed != null && range.firstStream() == 1 + numLf) {
                range = ModularFrameEncoder.treeSettings(effort, 30, 1 + numLf);
            }
            settings.add(range);
        }
        if (!s.extra().isEmpty()) {
            settings.add(ModularFrameEncoder.treeSettings(effort, 30, firstGroupStream));
        }
        if (settings.getFirst().firstStream() != 0) {
            var first = settings.removeFirst();
            settings.addFirst(new ModularEncoder.TreeSettings(0, first.kind(), first.predictors(), first.properties(),
                    first.maxPropertyValues(), first.nodeThreshold(), first.sampleFraction(),
                    first.fastDecodeMultiplier()));
        }
        streams.sort(Comparator.comparingInt(ModularEncoder.Stream::id));
        var modular = ModularEncoder.encode(streams, settings, EntropyEncoder.Params.forEffort(effort, true));
        vd.tokenizeHf(EntropyEncoder.Params.forEffort(effort, false),
                coding.progressive() ? FramePasses.PROGRESSIVE_REGIONS : new int[]{8});
        frame.modular = false;
        frame.gaborish = gaborish;
        var epf = 0;
        for (var threshold : new float[]{0.7f, 1.5f, 4.0f}) {
            if (distance >= threshold) {
                epf++;
            }
        }
        frame.epfIterations = epf;
        frame.xQmScale = vd.xQmScale();
        frame.bQmScale = vd.bQmScale();
        passes.apply(frame);
        flagFeatures(frame, splines, coding);
        var sections = new ArrayList<JxlBitWriter>();
        var lfGlobal = new JxlBitWriter(4096);
        writeFeatures(lfGlobal, header, patches, splines, frame, coding);
        vd.writeLfDequant(lfGlobal);
        vd.writeLfGlobalVarDct(lfGlobal);
        modular.writeGlobal(lfGlobal);
        if (extra != null) {
            modular.writeStream(extra.global(), lfGlobal);
        } else if (squeezed != null) {
            modular.writeStream(squeezed.global(), lfGlobal);
        }
        sections.add(lfGlobal);
        for (var i = 0; i < numLf; i++) {
            var w = new JxlBitWriter(4096);
            var lfGroup = i;
            var split = squeezed;
            vd.writeLfGroup(i, modular, w, () -> {
                if (split != null) {
                    split.writeLfGroup(modular, lfGroup, w);
                }
            });
            sections.add(w);
        }
        var hfGlobal = new JxlBitWriter(4096);
        vd.writeHfGlobal(modular, hfGlobal);
        sections.add(hfGlobal);
        for (var p = 0; p < passes.count(); p++) {
            for (var g = 0; g < vd.numGroups(); g++) {
                var w = new JxlBitWriter(8192);
                vd.writePassGroup(p, g, w);
                if (extra != null) {
                    extra.writeGroup(modular, g, w);
                } else if (squeezed != null) {
                    squeezed.writePassGroup(modular, p, g, w);
                }
                sections.add(w);
            }
        }
        CodestreamWriter.writeFrame(out, frame, header, sections, vd.numGroups(), passes.count());
    }

    private static ModularChannel channel(int[] plane, int width, int height) {
        var c = new ModularChannel(width, height, 0, 0);
        c.data = plane;
        return c;
    }
}
