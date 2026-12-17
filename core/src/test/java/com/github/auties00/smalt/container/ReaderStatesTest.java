package com.github.auties00.smalt.container;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.io.ReaderStates;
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

    /**
     * The fields that change outside the state, by the simple name of the demuxer.
     */
    private static final Map<String, Map<String, String>> NAMED = merged(
            named("AdtsDemuxer", SCRATCH, "headerBytes", "window"),
            named("AmrDemuxer", SCRATCH, "probe"),
            named("AssDemuxer", OPENED, "packets", "starts", "ends"),
            named("CafDemuxer", OPENED, "frames", "offsets"),
            named("DtsFramesDemuxer", CACHE, "buffer", "bufferLength", "bufferStart", "header", "window"),
            named("FlacDemuxer", CACHE, "base", "bufferLength", "bufferStart", "capacity", "data"),
            named("FlacDemuxer", OPENED, "cuesheet", "firstFrame", "nominalBlockSize", "seekOffsets", "seekSamples"),
            named("Iec61937Demuxer", SCRATCH, "payload", "preamble", "scan", "unitCorrupt", "unitCount", "unitEnds",
                    "unitSamples", "unitStarts", "unitTimes", "units", "unpacked"),
            named("LoasPayloadDemuxer", SCRATCH, "frame", "probe"),
            named("LoasPayloadDemuxer", OPENED, "baseConfig"),
            named("OggDemuxer", KNOWN, "described", "linkDurations", "linkStarts", "trustedCount",
                    "trustedPages"),
            named("RawAacPayloadDemuxer", CACHE, "buffer", "bufferLength", "bufferStart"),
            named("SelfDelimitedOpusDemuxer", SCRATCH, "header"),
            named("SubRipDemuxer", OPENED, "packets", "starts", "ends"),
            named("TsDemuxer", OPENED, "mapsDiscovered", "versions"),
            named("TtmlDemuxer", OPENED, "packets", "starts", "ends"),
            named("WebVttDemuxer", OPENED, "packets", "starts", "ends"));

    /**
     * The demuxers whose interrupted calls are not taken back yet.
     */
    private static final Set<String> PENDING = Set.of("ConcatDemuxer", "DashDemuxer", "DashLiveStream",
            "DiscontinuityDemuxer", "HlsDemuxer", "LiveStream", "MergedDemuxer", "FragmentKeyFrames", "TsKeyFrames",
            "MatroskaDemuxer", "Mp4Demuxer");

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
        try (var input = ReaderStatesTest.class.getResourceAsStream(path);
             var source = MediaSource.of(input.readAllBytes()); var demuxer = Containers.openDemuxer(source)) {
            demuxer.seek(100_000);
            return ReaderStates.references(demuxer);
        }
    }

    @Test
    @DisplayName("is saved and restored whole")
    void complete() throws IOException, MediaException, URISyntaxException, InterruptedException,
            IllegalAccessException {
        // the parsers and filters a test cannot create
        var references = Map.of("OggDemuxer", references("ogg/valid-opus.opus"),
                "TsDemuxer", references("mpegTs/valid-dvb-subtitles.ts"));
        var problems = new ArrayList<String>();
        for (var reader : ReaderStates.implementations(Demuxer.class, Demuxer.class)) {
            var name = reader.getSimpleName();
            if (PENDING.contains(name)) {
                continue;
            }
            try {
                ReaderStates.assertComplete(reader, NAMED.getOrDefault(name, Map.of()),
                        references.getOrDefault(name, Map.of()));
            } catch (AssertionError | IllegalAccessException exception) {
                problems.add(name + ": " + exception.getMessage());
            }
        }
        assertEquals(List.of(), problems);
    }
}
