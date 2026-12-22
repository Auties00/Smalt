package com.github.auties00.smalt.container;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.io.ReaderStates;
import com.github.auties00.smalt.video.VideoReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Holds every demuxer of this module to {@link ReaderStates}: what it changes while it reads is in the state an
 * interrupted call puts back.
 */
@DisplayName("the state of every demuxer")
class ReaderStatesTest {
    private static final String SCRATCH = "scratch memory, written before it is read in every call";

    private static final String CACHE = "bytes of the source and where they lie: a reader whose place is elsewhere "
            + "fills them again";

    private static final String KNOWN = "what was found of the source, which stays true wherever the demuxer is and is "
            + "shown only when a call ends";

    private static final String OPENED = "written only while the demuxer is opened";

    private static final String STEPS = "changes after the wait of a step of a refill, which a retry does not repeat";

    private static final String SET = "set by the caller between the calls that read";

    /**
     * The fields that change outside the state, by the simple name of the demuxer.
     */
    private static final Map<String, Map<String, String>> NAMED = merged(
            named("AdtsDemuxer", SCRATCH, "headerBytes", "window"),
            named("AmrDemuxer", SCRATCH, "probe"),
            named("AssDemuxer", OPENED, "packets", "starts", "ends"),
            named("CafDemuxer", OPENED, "frames", "offsets"),
            named("ConcatDemuxer", OPENED, "durations"),
            named("ConcatDemuxer", SET, "listener"),
            named("DashDemuxer", KNOWN, "found", "foundInManifest"),
            named("DashDemuxer", OPENED, "offsets"),
            named("DashLiveStream", KNOWN, "listed", "listedChunk", "listedEvents"),
            named("DashLiveStream", STEPS, "chunk", "chunkEvents", "last", "period", "progress", "representation"),
            named("DtsFramesDemuxer", CACHE, "buffer", "bufferLength", "bufferStart", "header", "window"),
            named("FlacDemuxer", CACHE, "base", "bufferLength", "bufferStart", "capacity", "data"),
            named("FlacDemuxer", OPENED, "cuesheet", "firstFrame", "nominalBlockSize", "seekOffsets", "seekSamples"),
            named("HlsDemuxer", KNOWN, "found"),
            named("Iec61937Demuxer", SCRATCH, "payload", "preamble", "scan", "unitCorrupt", "unitCount", "unitEnds",
                    "unitSamples", "unitStarts", "unitTimes", "units", "unpacked"),
            named("LiveStream", STEPS, "anchorDate", "anchorPosition", "anchorSequence", "anchorSequenceStart",
                    "anchorTime", "changed", "hinted", "loadedEnd", "nextPart", "nextSequence", "playlist", "shift",
                    "stalled", "text", "waited"),
            named("LoasPayloadDemuxer", SCRATCH, "frame", "probe"),
            named("LoasPayloadDemuxer", OPENED, "baseConfig"),
            named("MatroskaDemuxer", SCRATCH, "unpacked"),
            named("MatroskaDemuxer", KNOWN, "clusterIndex", "cuePositions", "cueTimes", "cuesLoaded", "scanPosition",
                    "scanner"),
            named("MatroskaDemuxer", OPENED, "retained"),
            named("MergedDemuxer", KNOWN, "adopted", "tracks"),
            named("MergedDemuxer", SET, "listener", "read"),
            named("Mp4Demuxer", SCRATCH, "multiKeyPairs", "plain", "scratch"),
            named("Mp4Demuxer", CACHE, "window", "windowLength", "windowStart"),
            named("Mp4Demuxer", KNOWN, "eventList"),
            named("Mp4Demuxer", OPENED, "active", "allTracks"),
            named("OggDemuxer", KNOWN, "described", "linkDurations", "linkStarts", "trustedCount",
                    "trustedPages"),
            named("RawAacPayloadDemuxer", CACHE, "buffer", "bufferLength", "bufferStart"),
            named("SelfDelimitedOpusDemuxer", SCRATCH, "header"),
            named("SubRipDemuxer", OPENED, "packets", "starts", "ends"),
            named("TsDemuxer", OPENED, "versions"),
            named("TsKeyFrames", OPENED, "keys"),
            named("TtmlDemuxer", OPENED, "packets", "starts", "ends"),
            named("WebVttDemuxer", OPENED, "packets", "starts", "ends"));

    private static Map.Entry<String, Map<String, String>> named(String reader, String reason, String... fields) {
        var named = new HashMap<String, String>();
        for (var field : fields) {
            named.put(field, reason);
        }
        return Map.entry(reader, named);
    }

    @SafeVarargs
    private static Map<String, Map<String, String>> merged(Map.Entry<String, Map<String, String>>... entries) {
        var merged = new HashMap<String, Map<String, String>>();
        for (var entry : entries) {
            merged.computeIfAbsent(entry.getKey(), _ -> new HashMap<>()).putAll(entry.getValue());
        }
        return merged;
    }

    /**
     * Returns what the state of a demuxer refers to after a seek in a sample.
     */
    private static Map<String, Object> references(String sample) throws IOException, MediaException,
            InterruptedException, IllegalAccessException {
        var path = "/com/github/auties00/smalt/fuzz/DemuxerFuzzTestInputs/" + sample;
        // read once, as some state is only there for such a source
        try (var input = ReaderStatesTest.class.getResourceAsStream(path); var source = MediaSource.of(input,
                input.available()); var demuxer = Containers.openDemuxer(source)) {
            demuxer.seek(100_000);
            return ReaderStates.references(demuxer);
        }
    }

    @Test
    @DisplayName("is saved and restored whole")
    void complete() throws IOException, MediaException, URISyntaxException, InterruptedException,
            IllegalAccessException {
        // the parsers and filters a test cannot create
        var references = Map.of("MatroskaDemuxer", references("matroska/valid-vp9-opus-srt.mkv"),
                "Mp4Demuxer", references("mp4/valid-fragmented.mp4"), "OggDemuxer", references("ogg/valid-opus.opus"),
                "TsDemuxer", references("mpegTs/valid-dvb-subtitles.ts"));
        var problems = new ArrayList<String>();
        for (var reader : ReaderStates.implementations(Demuxer.class, Demuxer.class)) {
            var name = reader.getSimpleName();
            try {
                ReaderStates.assertComplete(reader, NAMED.getOrDefault(name, Map.of()),
                        references.getOrDefault(name, Map.of()));
            } catch (AssertionError | IllegalAccessException exception) {
                problems.add(name + ": " + exception.getMessage());
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    @DisplayName("is saved and restored whole for animation and page readers too")
    void images() throws IOException, URISyntaxException {
        // a wrapper without a state of its own, and a frame that is already decoded
        var none = Set.of("ImageRegions", "StillAnimationReader");
        var place = "the delegate and the frame it has reached, a cache: a call whose frame lies elsewhere moves it";
        var named = Map.of("SeekableAnimationReader", Map.of("delegate", place, "reached", place, "start", place,
                "found", place, "failed", place, "ended", place));
        var problems = new ArrayList<String>();
        for (var reader : ReaderStates.implementations(Demuxer.class, AnimationReader.class, PageReader.class)) {
            var name = reader.getSimpleName();
            if (none.contains(name.isEmpty() ? reader.getEnclosingClass().getSimpleName() : name)) {
                continue;
            }
            try {
                ReaderStates.assertComplete(reader, named.getOrDefault(name, Map.of()), Map.of());
            } catch (AssertionError | IllegalAccessException exception) {
                problems.add(name + ": " + exception.getMessage());
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    @DisplayName("has no field of an audio or video reader that was not considered")
    void streams() throws IllegalAccessException {
        var step = "changes after the last wait of a step, which a call made again does not repeat";
        var block = "the block a read returns, valid until the next call";
        var audio = new HashMap<String, String>();
        for (var field : List.of("submitting", "decoder")) {
            audio.put(field, step);
        }
        audio.put("timing", KNOWN);
        audio.put("seekFailed", "put back by hand when an interrupt ends a seek");
        audio.put("integerBlock", block);
        audio.put("recent", step);
        audio.put("head", step);
        audio.put("headEnded", step);
        audio.put("checked", KNOWN);
        audio.put("timestampsDistrusted", KNOWN);
        audio.put("settled", KNOWN);
        audio.put("held", "apart keeps what a seek reads ahead into a queue that outlives it");
        audio.put("heldBytes", "follows held");
        audio.put("heldTaken", "set at the start of every seek and read only inside it");
        audio.put("demuxerMoved", "set at the start of every seek and read only inside it");
        ReaderStates.assertComplete(AudioReader.class, audio, Map.of());
        var video = new HashMap<String, String>();
        for (var field : List.of("candidate", "config", "decoder", "decoding", "dropBefore", "ended", "failures",
                "finished", "finishing", "following", "observedInterval", "previousPts", "submitting", "switching")) {
            video.put(field, step);
        }
        ReaderStates.assertComplete(VideoReader.class, video, Map.of());
    }
}
