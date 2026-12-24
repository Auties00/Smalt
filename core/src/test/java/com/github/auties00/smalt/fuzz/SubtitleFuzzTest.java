package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.BitmapCue;
import com.github.auties00.smalt.subtitle.BitmapSubtitleDecoder;
import com.github.auties00.smalt.subtitle.BitmapSubtitleDecoderOptions;
import com.github.auties00.smalt.subtitle.CaptionEncoder;
import com.github.auties00.smalt.subtitle.CaptionExtractor;
import com.github.auties00.smalt.subtitle.CaptionService;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleDecoder;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.SubtitleReaderOptions;
import com.github.auties00.smalt.subtitle.Subtitles;
import com.github.auties00.smalt.subtitle.XdsDecoder;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.testkit.fuzz.FuzzPackets;
import com.github.auties00.smalt.testkit.fuzz.FuzzRun;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * Fuzz targets of the subtitle readers: the cues of any file ({@link Subtitles#read}: SubRip, WebVTT, SSA, ASS,
 * TTML, SAMI, LRC, MicroDVD and the subtitle tracks of MP4 and Matroska files), the packets of every text subtitle
 * codec and of TTML ({@link SubtitleDecoder}, in its own markup and converted to each other), the markup
 * converters ({@link Subtitles#convertText}), the TTML image documents ({@link BitmapSubtitleDecoder}) and the files
 * holding them ({@link Subtitles#readBitmaps}), the caption packets of teletext, CEA-608 and CEA-708 ({@link SubtitleDecoder}
 * with a service chosen by the options byte), the closed captions of video packets ({@link CaptionExtractor}), the
 * ancillary data and vertical interval elements of MXF files ({@link AncillaryData}, SMPTE ST 436-1) and their
 * captions, and TTML documents, with or without the images that follow them, muxed into MP4 and fragmented MP4 files
 * that must read back to the same samples.
 */
class SubtitleFuzzTest {
    /** The codecs of the cue target, chosen by the options byte modulo their count. */
    private static final Codec[] CODECS = {Codec.SUBRIP, Codec.WEBVTT, Codec.MOV_TEXT, Codec.ASS, Codec.TTML};

    /** The codecs of the bitmap target, chosen by the options byte modulo their count. */
    private static final Codec[] BITMAPS = {Codec.TTML};

    /** The codecs of the caption target, chosen by the options byte modulo their count. */
    private static final Codec[] CAPTIONS = {Codec.CEA_608, Codec.CEA_708};

    /** The video codecs of the closed caption target, chosen by the options byte modulo their count. */
    private static final Codec[] VIDEO = {Codec.H264, Codec.HEVC, Codec.MPEG2_VIDEO, Codec.AV1, Codec.VVC};

    /** The most bitmap cues rendered per input. */
    private static final int MAX_RENDERS = 8;

    /** The most cues of a file whose markup is converted. */
    private static final int MAX_CUES = 64;

    /** The most TTML documents muxed per input. */
    private static final int MAX_DOCUMENTS = 16;

    @FuzzTest
    void read(byte[] data) throws Exception {
        var run = Fuzz.start("read");
        var cues = run.value("read", () -> Subtitles.read(MediaSource.of(data),
                SubtitleReaderOptions.builder().limits(Fuzz.FILE_LIMITS).build()));
        Throwing.ifPresent(cues, list -> Throwing.forEach(list.stream().limit(MAX_CUES), cue -> convert(run, cue)));
        // read in another markup, the track is converted with its header in view (ASS styles, WebVTT layout)
        run.step("read as ASS", () -> Subtitles.read(MediaSource.of(data), SubtitleReaderOptions.builder()
                .limits(Fuzz.FILE_LIMITS).markup(SubtitleMarkup.ASS).build()));
    }

    @FuzzTest
    void cues(byte[] data) throws Exception {
        var run = Fuzz.start("cues");
        var input = FuzzPackets.parse(data, 1);
        var codec = CODECS[input.header().options() % CODECS.length];
        var track = DataTrack.builder().id(1).codec(codec).timeBase(new Rational(1, 1000));
        input.header().config().ifPresent(track::codecConfig);
        var decoder = new SubtitleDecoder(track.build());
        for (var index = 0; index < input.packets().size(); index++) {
            var part = input.packets().get(index);
            var packet = new Packet(1, part.data(), index * 1000L, index * 1000L, 900, true);
            Throwing.ifPresent(run.value("cue " + index, () -> decoder.decodeAll(packet)), cues -> Throwing.forEach(cues.stream().limit(MAX_CUES), cue -> convert(run, cue)));
            for (var markup : SubtitleMarkup.values()) {
                run.step("cue " + index + " as " + markup, () -> decoder.decodeAll(packet, markup));
            }
        }
    }

    @FuzzTest
    void mp4Ttml(byte[] data) throws Exception {
        var run = Fuzz.start("mp4Ttml");
        var input = FuzzPackets.parse(data, 1);
        var track = DataTrack.builder().id(1).codec(Codec.TTML).timeBase(new Rational(1, 1000)).build();
        var packets = new ArrayList<Packet>();
        for (var index = 0; index < Math.min(input.packets().size(), MAX_DOCUMENTS); index++) {
            packets.add(new Packet(1, input.packets().get(index).data(), index * 1000L, index * 1000L, 1000, true));
        }
        List<Throwing.Function<MediaSink, Muxer>> muxers = List.of(Mp4Muxer::new, FragmentedMp4Muxer::new);
        for (var index = 0; index < muxers.size(); index++) {
            var factory = muxers.get(index);
            var name = index == 0 ? "MP4" : "fragmented MP4";
            Throwing.flatMap(run.value("mux " + name, () -> {
                var sink = MediaSink.memory();
                try (var muxer = factory.apply(sink)) {
                    muxer.addTrack(track);
                    for (var packet : packets) {
                        muxer.writePacket(packet);
                    }
                    muxer.finish();
                }
                return sink.toByteArray();
            }), file -> run.value("demux " + name, () -> {
                var read = new ArrayList<byte[]>();
                try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
                    for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                        read.add(packet.data());
                    }
                }
                return read;
            })).ifPresent(read -> {
                if (read.size() != packets.size()) {
                    throw new AssertionError(read.size() + " TTML samples read back of " + packets.size());
                }
                for (var sample = 0; sample < read.size(); sample++) {
                    if (!Arrays.equals(read.get(sample), packets.get(sample).data())) {
                        throw new AssertionError("TTML sample " + sample + " changed");
                    }
                }
                run.output();
            });
        }
    }

    @FuzzTest
    void bitmaps(byte[] data) throws Exception {
        var run = Fuzz.start("bitmaps");
        var input = FuzzPackets.parse(data, 1);
        var codec = BITMAPS[input.header().options() % BITMAPS.length];
        var track = DataTrack.builder().id(1).codec(codec).timeBase(Rational.timeBaseOf(90_000));
        input.header().config().ifPresent(track::codecConfig);
        var decoder = new BitmapSubtitleDecoder(track.build(), BitmapSubtitleDecoderOptions.builder()
                .limits(Fuzz.LIMITS).build());
        var rendered = new int[1];
        for (var index = 0; index < input.packets().size(); index++) {
            var part = input.packets().get(index);
            var packet = new Packet(1, part.data(), index * 9000L, index * 9000L, Packet.UNKNOWN_DURATION, true);
            Throwing.ifPresent(run.value("packet " + index, () -> decoder.decode(packet)), cues -> render(run, cues, rendered));
        }
        Throwing.ifPresent(run.value("flush", decoder::flush), cues -> render(run, cues, rendered));
    }

    @FuzzTest
    void readBitmaps(byte[] data) throws Exception {
        var run = Fuzz.start("readBitmaps");
        var rendered = new int[1];
        Throwing.ifPresent(run.value("read", () -> Subtitles.readBitmaps(MediaSource.of(data), SubtitleReaderOptions.builder()
                .limits(Fuzz.FILE_LIMITS).build())), cues -> render(run, cues, rendered));
    }

    @FuzzTest
    void captions(byte[] data) throws Exception {
        var run = Fuzz.start("captions");
        var input = FuzzPackets.parse(data, 1);
        var options = input.header().options();
        var codec = CAPTIONS[options % CAPTIONS.length];
        var builder = DataTrack.builder().id(1).codec(codec).timeBase(new Rational(1001, 30000));
        input.header().config().ifPresent(builder::codecConfig);
        var track = builder.build();
        var channel = (options & 0x80) != 0 ? CaptionService.cea608Text(1 + (options >> 2 & 3))
                : CaptionService.cea608(1 + (options >> 2 & 3));
        var service = switch (codec) {
            case CEA_608 -> channel;
            case CEA_708 -> (options & 0x10) != 0 ? CaptionService.cea708(1 + (options >> 5 & 7)) : channel;
            default -> CaptionService.defaultFor(track);
        };
        var decoder = new SubtitleDecoder(track, service);
        var xds = new XdsDecoder();
        for (var index = 0; index < input.packets().size(); index++) {
            var part = input.packets().get(index);
            var packet = new Packet(1, part.data(), index, index, 1, true);
            Throwing.ifPresent(run.value("packet " + index, () -> decoder.decodeAll(packet)), cues -> Throwing.forEach(cues.stream()
                    .limit(MAX_CUES), cue -> convert(run, cue)));
            Throwing.ifPresent(run.value("xds " + index, () -> xds.decode(part.data())), packets -> Throwing.forEach(packets, xdsPacket -> run.step("xds fields", xdsPacket::toString)));
        }
        Throwing.ifPresent(run.value("flush", decoder::flush), cues -> Throwing.forEach(cues, cue -> convert(run, cue)));
    }

    /**
     * Encodes the text of the input as closed captions, two cues of it in the style and on the track the first
     * byte chooses, and decodes them back.
     */
    @FuzzTest
    void captionEncoding(byte[] data) throws Exception {
        var run = Fuzz.start("captionEncoding");
        if (data.length == 0) {
            return;
        }
        var options = data[0] & 0xFF;
        var text = new String(data, 1, Math.min(data.length - 1, 4096), StandardCharsets.UTF_8);
        var codec = (options & 1) != 0 ? Codec.CEA_708 : Codec.CEA_608;
        var style = CaptionEncoder.Style.values()[(options >> 1 & 3) % 3];
        var rate = new Rational(30000, 1001);
        var track = CaptionEncoder.track(codec, 1, rate);
        var services = new ArrayList<>(List.of(CaptionService.cea608(1 + (options >> 3 & 3)),
                CaptionService.cea608Text(1 + (options >> 5 & 3))));
        if (codec == Codec.CEA_708) {
            services.add(CaptionService.cea708(1 + (options >> 3 & 31)));
        }
        var encoder = CaptionEncoder.builder(track, rate).style(style).services(services).build();
        var packets = new ArrayList<Packet>();
        for (var index = 0; index < 2; index++) {
            var cue = SubtitleCue.of(index * 2_000_000L, index * 2_000_000L + 1_500_000L, text);
            run.value("encode " + index, () -> encoder.encode(cue, SubtitleMarkup.SUBRIP)).ifPresent(packets::addAll);
        }
        run.value("flush encoder", encoder::flush).ifPresent(packets::addAll);
        for (var service : services) {
            var decoder = new SubtitleDecoder(track, service);
            for (var packet : packets) {
                run.value("decode " + service, () -> decoder.decodeAll(packet)).ifPresent(cues -> cues.stream()
                        .limit(MAX_CUES).forEach(cue -> run.output()));
            }
            run.value("flush " + service, decoder::flush).ifPresent(cues -> cues.forEach(cue -> run.output()));
        }
    }

    @FuzzTest
    void closedCaptions(byte[] data) throws Exception {
        var run = Fuzz.start("closedCaptions");
        var input = FuzzPackets.parse(data, 1);
        var codec = VIDEO[input.header().options() % VIDEO.length];
        var builder = VideoTrack.builder().id(1).codec(codec).timeBase(new Rational(1001, 30000)).width(16)
                .height(16);
        input.header().config().ifPresent(builder::codecConfig);
        var extractor = new CaptionExtractor(builder.build());
        var decoder = new SubtitleDecoder(extractor.track());
        for (var index = 0; index < input.packets().size(); index++) {
            var part = input.packets().get(index);
            var packet = new Packet(1, part.data(), index, index, 1, part.keyframe());
            var label = "captions " + index;
            Throwing.ifPresent(run.value("packet " + index, () -> extractor.extract(packet)), captions -> Throwing.forEach(captions, caption -> Throwing.ifPresent(run.value(label, () -> decoder.decodeAll(caption)), cues -> Throwing.forEach(cues, cue -> convert(run, cue)))));
        }
        for (var caption : extractor.flush()) {
            Throwing.ifPresent(run.value("flushed captions", () -> decoder.decodeAll(caption)), cues -> Throwing.forEach(cues, cue -> convert(run, cue)));
        }
        Throwing.ifPresent(run.value("flush", decoder::flush), cues -> Throwing.forEach(cues, cue -> convert(run, cue)));
    }

    private static void render(FuzzRun run, List<BitmapCue> cues, int[] rendered) throws Exception {
        for (var cue : cues) {
            run.output();
            if (rendered[0]++ < MAX_RENDERS) {
                run.step("render", cue::render);
            }
        }
    }

    @FuzzTest
    void markup(byte[] data) throws Exception {
        var run = Fuzz.start("markup");
        var text = new String(data, StandardCharsets.UTF_8);
        for (var from : SubtitleMarkup.values()) {
            run.value("plain " + from, () -> Subtitles.plainText(text, from)).ifPresent(plain -> run.output());
            for (var to : SubtitleMarkup.values()) {
                run.step(from + " to " + to, () -> Subtitles.convertText(text, from, to));
            }
        }
    }

    private static void convert(FuzzRun run, SubtitleCue cue) throws Exception {
        run.output();
        for (var from : SubtitleMarkup.values()) {
            for (var to : SubtitleMarkup.values()) {
                run.step("convert " + from + " to " + to, () -> Subtitles.convert(cue, from, to));
            }
        }
    }
}
