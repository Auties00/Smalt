package com.github.auties00.smalt.harness.siblings;

import com.github.auties00.smalt.audio.aac.AacDecoderOptions;
import com.github.auties00.smalt.audio.aac.AacEncoderOptions;
import com.github.auties00.smalt.audio.ac3.Ac3DecoderOptions;
import com.github.auties00.smalt.audio.ac3.Ac3EncoderOptions;
import com.github.auties00.smalt.audio.ac3.Eac3EncoderOptions;
import com.github.auties00.smalt.audio.alac.AlacEncoderOptions;
import com.github.auties00.smalt.audio.flac.FlacEncoderOptions;
import com.github.auties00.smalt.audio.mp3.Mp3DecoderOptions;
import com.github.auties00.smalt.audio.mp3.Mp3EncoderOptions;
import com.github.auties00.smalt.audio.opus.OpusEncoderOptions;
import com.github.auties00.smalt.audio.vorbis.VorbisEncoderOptions;
import com.github.auties00.smalt.image.avif.AvifEncoderOptions;
import com.github.auties00.smalt.image.bmp.BmpEncoderOptions;
import com.github.auties00.smalt.image.gif.GifEncoderOptions;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.image.jpeg.JpegEncoderOptions;
import com.github.auties00.smalt.image.jxl.JxlEncoderOptions;
import com.github.auties00.smalt.image.png.ApngEncoderOptions;
import com.github.auties00.smalt.image.png.PngEncoderOptions;
import com.github.auties00.smalt.image.tiff.TiffEncoderOptions;
import com.github.auties00.smalt.image.webp.WebpAnimationEncoderOptions;
import com.github.auties00.smalt.image.webp.WebpEncoderOptions;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.video.av1.Av1Decoder;
import com.github.auties00.smalt.video.av1.Av1DecoderOptions;
import com.github.auties00.smalt.video.av1.Av1Encoder;
import com.github.auties00.smalt.video.av1.Av1EncoderOptions;
import com.github.auties00.smalt.video.h264.H264Decoder;
import com.github.auties00.smalt.video.h264.H264DecoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.hevc.HevcDecoder;
import com.github.auties00.smalt.video.hevc.HevcDecoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoder;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.vp8.Vp8Decoder;
import com.github.auties00.smalt.video.vp8.Vp8Encoder;
import com.github.auties00.smalt.video.vp8.Vp8EncoderOptions;
import com.github.auties00.smalt.video.vp9.Vp9Decoder;
import com.github.auties00.smalt.video.vp9.Vp9Encoder;
import com.github.auties00.smalt.video.vp9.Vp9EncoderOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What one codec lets a caller choose and its sibling does not. The lists go into the report, for the owner to judge:
 * a missing option is no failure. What two siblings both have is held to one shape.
 */
@Tag("harness")
@Tag("harness-siblings")
@DisplayName("Siblings match: options and methods")
class OptionSiblingsTest {
    private static final Pattern CODEC =
            Pattern.compile("H264|Hevc|Vp8|Vp9|Av1|Aac|Eac3|Ac3|Mp3|Opus|Vorbis|Flac|Alac");

    /**
     * Classes that stand for the same thing.
     *
     * @param types the classes: options, whose builder methods are compared, or codecs, whose methods are
     */
    private record Family(List<Class<?>> types) {
    }

    private static List<Case<Family>> families() {
        return List.of(
                family("video-encoder", "h264-hevc", H264EncoderOptions.class, HevcEncoderOptions.class),
                family("video-encoder", "vp8-vp9", Vp8EncoderOptions.class, Vp9EncoderOptions.class),
                family("video-encoder", "vp9-av1", Vp9EncoderOptions.class, Av1EncoderOptions.class),
                family("video-decoder", "h264-hevc-av1", H264DecoderOptions.class, HevcDecoderOptions.class,
                        Av1DecoderOptions.class),
                family("video-encoder", "methods-h264-hevc", H264Encoder.class, HevcEncoder.class),
                family("video-encoder", "methods-vp8-vp9-av1", Vp8Encoder.class, Vp9Encoder.class, Av1Encoder.class),
                family("video-decoder", "methods-h264-hevc", H264Decoder.class, HevcDecoder.class),
                family("video-decoder", "methods-vp8-vp9-av1", Vp8Decoder.class, Vp9Decoder.class, Av1Decoder.class),
                family("audio-encoder", "ac3-eac3", Ac3EncoderOptions.class, Eac3EncoderOptions.class),
                family("audio-encoder", "flac-alac", FlacEncoderOptions.class, AlacEncoderOptions.class),
                family("audio-encoder", "lossy", AacEncoderOptions.class, Mp3EncoderOptions.class,
                        OpusEncoderOptions.class, VorbisEncoderOptions.class, Ac3EncoderOptions.class),
                family("audio-decoder", "aac-ac3-mp3", AacDecoderOptions.class, Ac3DecoderOptions.class,
                        Mp3DecoderOptions.class),
                family("still-encoder", "heic-avif", HeicEncoderOptions.class, AvifEncoderOptions.class),
                family("still-encoder", "png-apng", PngEncoderOptions.class, ApngEncoderOptions.class),
                family("still-encoder", "webp-animated-webp", WebpEncoderOptions.class,
                        WebpAnimationEncoderOptions.class),
                family("still-encoder", "all", JpegEncoderOptions.class, PngEncoderOptions.class,
                        ApngEncoderOptions.class, GifEncoderOptions.class, BmpEncoderOptions.class,
                        TiffEncoderOptions.class, WebpEncoderOptions.class, JxlEncoderOptions.class,
                        AvifEncoderOptions.class, HeicEncoderOptions.class));
    }

    private static Case<Family> family(String kind, String name, Class<?>... types) {
        return new Case<>(kind, name, new Family(List.of(types)));
    }

    @TestFactory
    @DisplayName("the options of siblings are listed, and a shared one takes the same values")
    Stream<DynamicTest> options() throws Exception {
        return Check.of(OptionSiblingsTest.class).cases("options", families(), OptionSiblingsTest::compare);
    }

    private static void compare(Family family, CaseRun run) {
        var shapes = new LinkedHashMap<String, Map<String, Set<String>>>();
        for (var type : family.types()) {
            var shape = shape(type);
            run.expect("read", !shape.isEmpty(), type + " offers nothing");
            shapes.put(type.getSimpleName(), shape);
        }
        var names = new TreeSet<String>();
        shapes.values().forEach(shape -> names.addAll(shape.keySet()));
        // of a pair everything counts; of many, what most of them have
        var enough = family.types().size() == 2 ? 1 : (family.types().size() + 1) / 2;
        var missing = new ArrayList<String>();
        var shapesDiffer = new ArrayList<String>();
        for (var name : names) {
            var has = shapes.entrySet().stream().filter(shape -> shape.getValue().containsKey(name)).toList();
            if (has.size() < shapes.size() && has.size() >= enough) {
                missing.add(name + ": " + String.join(", ", shapes.entrySet().stream().filter(shape -> !shape.getValue()
                        .containsKey(name)).map(Map.Entry::getKey).toList()) + " lacks it");
            }
            if (has.stream().map(shape -> neutral(shape.getValue().get(name))).distinct().count() > 1) {
                shapesDiffer.add(name + ": " + has.stream().map(shape -> shape.getKey() + " " + shape.getValue()
                        .get(name)).toList());
            }
        }
        run.measure("report.missing", missing);
        run.measure("report.other-values", shapesDiffer);
    }

    /** Returns the types an option takes without the names of codecs: a speed is a speed in all of them. */
    private static String neutral(Set<String> takes) {
        return CODEC.matcher(takes.toString()).replaceAll("");
    }

    /** Returns the settings of a class of options, or the methods of a codec, with what they take. */
    private static Map<String, Set<String>> shape(Class<?> type) {
        var builder = Arrays.stream(type.getDeclaredClasses()).filter(inner -> inner.getSimpleName().equals("Builder"))
                .findFirst();
        var shape = new TreeMap<String, Set<String>>();
        for (var method : (builder.isPresent() ? builder.get() : type).getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers())
                    && !method.isBridge() && (builder.isEmpty() || setting(method, builder.get()))) {
                shape.computeIfAbsent(method.getName(), name -> new TreeSet<>()).add(String.join(" ",
                        Arrays.stream(method.getParameterTypes()).map(Class::getSimpleName).toList()));
            }
        }
        return shape;
    }

    private static boolean setting(Method method, Class<?> builder) {
        // noExif() and automaticBitrate() take back what exif(...) and bitrate(...) set
        return method.getReturnType() == builder && method.getParameterCount() > 0;
    }
}
