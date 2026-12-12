package com.github.auties00.smalt.testkit.fuzz;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.dash.DashDemuxer;
import com.github.auties00.smalt.container.dash.DashDemuxerOptions;
import com.github.auties00.smalt.container.hls.HlsDemuxer;
import com.github.auties00.smalt.container.hls.HlsDemuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The input format and the driver of the fuzz targets of adaptive streaming presentations (HLS playlists and DASH
 * manifests), which name other files: the manifest, then each file it names, the parts separated by the marker
 * {@code FUZZ-TAG}; a file part is its name, a line feed and its bytes. The driver resolves the names the demuxer asks
 * for among the parts, so that a mutation of one segment leaves the manifest and the others intact.
 *
 * <p>A live HLS input ({@link #liveHls(byte[])}) or DASH input ({@link #liveDash(byte[])}) may hold several parts of
 * one name, the versions of a playlist or manifest a server publishes in turn: the manifest is served at
 * {@link #LIVE_MANIFEST} or {@link #LIVE_DASH_MANIFEST}, followed by the parts of that name.
 */
public final class FuzzPresentations {
    /** The marker between the parts. */
    private static final byte[] MARKER = "FUZZ-TAG".getBytes(StandardCharsets.US_ASCII);

    private FuzzPresentations() {
        throw new AssertionError();
    }

    /**
     * Packs a presentation into the input format.
     *
     * @param manifest the manifest
     * @param files the files it names, by the name it gives them
     * @return the input
     */
    public static byte[] pack(byte[] manifest, Map<String, byte[]> files) {
        return pack(manifest, List.copyOf(files.entrySet()));
    }

    /**
     * Packs a presentation whose files may have several versions into the input format.
     *
     * @param manifest the manifest
     * @param files the files it names, by the name it gives them, each version of a file after the one before
     * @return the input
     */
    public static byte[] pack(byte[] manifest, List<Map.Entry<String, byte[]>> files) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(manifest);
        for (var entry : files) {
            out.writeBytes(MARKER);
            out.writeBytes((entry.getKey() + "\n").getBytes(StandardCharsets.UTF_8));
            out.writeBytes(entry.getValue());
        }
        return out.toByteArray();
    }

    /**
     * An input unpacked.
     *
     * @param manifest the manifest
     * @param files the files, by name
     */
    public record Presentation(byte[] manifest, Map<String, byte[]> files) {
        /** {@return the options of a demuxer that reads the files of the presentation} */
        public DemuxerOptions options() {
            DataReferenceResolver resolver = reference -> Optional.ofNullable(files.get(reference.location()))
                    .map(MediaSource::of);
            return DemuxerOptions.builder().limits(Fuzz.LIMITS).dataReferences(resolver).build();
        }
    }

    /**
     * Unpacks an input.
     *
     * @param data the input
     * @return the presentation; a part without a line feed names a file of no bytes
     */
    public static Presentation unpack(byte[] data) {
        var files = new LinkedHashMap<String, byte[]>();
        var manifest = unpack(data, (name, bytes) -> files.put(name, bytes));
        return new Presentation(manifest, files);
    }

    /**
     * Splits an input into its manifest and its file parts.
     *
     * @param data the input
     * @param files receives each file part, by name, in order
     * @return the manifest
     */
    private static byte[] unpack(byte[] data, java.util.function.BiConsumer<String, byte[]> files) {
        var end = indexOf(data, 0);
        var manifest = Arrays.copyOfRange(data, 0, end < 0 ? data.length : end);
        while (end >= 0) {
            var start = end + MARKER.length;
            end = indexOf(data, start);
            var part = Arrays.copyOfRange(data, start, end < 0 ? data.length : end);
            var newline = 0;
            while (newline < part.length && part[newline] != '\n') {
                newline++;
            }
            var name = new String(part, 0, newline, StandardCharsets.UTF_8);
            files.accept(name, newline < part.length ? Arrays.copyOfRange(part, newline + 1, part.length)
                    : new byte[0]);
        }
        return manifest;
    }

    private static int indexOf(byte[] data, int from) {
        outer:
        for (var at = from; at + MARKER.length <= data.length; at++) {
            for (var index = 0; index < MARKER.length; index++) {
                if (data[at + index] != MARKER[index]) {
                    continue outer;
                }
            }
            return at;
        }
        return -1;
    }

    /**
     * Demuxes a presentation of one format: recognizes its manifest, opens it with the files of the input, reads its
     * tracks and every packet, and seeks to the start and the middle.
     *
     * <p>An input whose manifest {@link Containers#detect} does not recognize as {@code format} is skipped.
     *
     * @param format {@link ContainerFormat#HLS} or {@link ContainerFormat#DASH}
     * @param data the input
     * @return the run
     */
    public static FuzzRun demuxer(ContainerFormat format, byte[] data) throws Exception {
        var run = Fuzz.start(format.name());
        var presentation = unpack(data);
        var detected = run.value("detect", () -> Containers.detect(MediaSource.of(presentation.manifest()))
                .orElse(null));
        if (detected.isEmpty() || detected.get() != format) {
            run.skip("detected " + detected.map(Enum::name).orElse("nothing"));
            return run;
        }
        run.step("demux", () -> {
            try (var demuxer = Containers.openDemuxer(MediaSource.of(presentation.manifest()), presentation.options())) {
                for (var track : demuxer.tracks()) {
                    demuxer.trackMetadata(track.id());
                    demuxer.trackDisposition(track.id());
                }
                var duration = demuxer.durationMicros();
                drain(run, demuxer, Fuzz.MAX_PACKETS);
                if (demuxer.isSeekable()) {
                    demuxer.seek(0);
                    drain(run, demuxer, 16);
                    if (duration > 0) {
                        demuxer.seek(duration / 2);
                        drain(run, demuxer, 16);
                    }
                }
            }
        });
        return run;
    }

    /**
     * The location a live HLS input's manifest is served at.
     */
    public static final String LIVE_MANIFEST = "live.m3u8";

    /**
     * Follows a live HLS presentation: opens its manifest by {@link #LIVE_MANIFEST} with every HLS option set (the
     * lowest-bandwidth variant, one English rendition per group, the {@code EXT-X-START} honored, the playlists
     * followed from near their end without waiting, a stall timeout of a microsecond), reads its tracks, variants and
     * date ranges and its packets. Each request of a file returns its next version, the last one from then on.
     *
     * <p>An input whose manifest {@link Containers#detect} does not recognize as HLS is skipped.
     *
     * @param data the input
     * @return the run
     */
    public static FuzzRun liveHls(byte[] data) throws Exception {
        var run = Fuzz.start("HLS_LIVE");
        var versions = new LinkedHashMap<String, List<byte[]>>();
        var manifest = unpack(data, (name, bytes) -> versions.computeIfAbsent(name, key -> new ArrayList<>())
                .add(bytes));
        versions.computeIfAbsent(LIVE_MANIFEST, key -> new ArrayList<>()).addFirst(manifest);
        var detected = run.value("detect", () -> Containers.detect(MediaSource.of(manifest)).orElse(null));
        if (detected.isEmpty() || detected.get() != ContainerFormat.HLS) {
            run.skip("detected " + detected.map(Enum::name).orElse("nothing"));
            return run;
        }
        run.step("follow", () -> {
            var options = DemuxerOptions.builder().limits(Fuzz.LIMITS).dataReferences(versioned(versions)).build();
            var hlsOptions = HlsDemuxerOptions.builder().followLive(true).honorStart(true)
                    .variantSelector(HlsDemuxerOptions.VariantSelector.lowestBandwidth())
                    .preferredLanguages(List.of("en")).liveStallTimeout(Duration.ofNanos(1000)).sleeper(duration -> {
                    }).build();
            try (var demuxer = HlsDemuxer.open(LIVE_MANIFEST, options, hlsOptions)) {
                for (var track : demuxer.tracks()) {
                    demuxer.trackMetadata(track.id());
                    demuxer.trackDisposition(track.id());
                }
                demuxer.variants();
                demuxer.durationMicros();
                drain(run, demuxer, Fuzz.MAX_PACKETS);
                demuxer.dateRanges();
            }
        });
        return run;
    }

    /**
     * The location a live DASH input's manifest is served at.
     */
    public static final String LIVE_DASH_MANIFEST = "live.mpd";

    /**
     * Follows a dynamic DASH manifest: opens it by {@link #LIVE_DASH_MANIFEST} with every DASH option set (the
     * lowest-bandwidth representation, one English audio and text adaptation set, the manifest followed from the
     * start of its time-shift buffer on a clock that starts at 2026-01-01T00:00:01.5Z and that each wait advances
     * without waiting, a stall timeout of a second), reads its tracks, representations and events and its packets.
     * Each request of a file returns its next version, the last one from then on.
     *
     * <p>An input whose manifest {@link Containers#detect} does not recognize as DASH is skipped.
     *
     * @param data the input
     * @return the run
     */
    public static FuzzRun liveDash(byte[] data) throws Exception {
        var run = Fuzz.start("DASH_LIVE");
        var versions = new LinkedHashMap<String, List<byte[]>>();
        var manifest = unpack(data, (name, bytes) -> versions.computeIfAbsent(name, key -> new ArrayList<>())
                .add(bytes));
        versions.computeIfAbsent(LIVE_DASH_MANIFEST, key -> new ArrayList<>()).addFirst(manifest);
        var detected = run.value("detect", () -> Containers.detect(MediaSource.of(manifest)).orElse(null));
        if (detected.isEmpty() || detected.get() != ContainerFormat.DASH) {
            run.skip("detected " + detected.map(Enum::name).orElse("nothing"));
            return run;
        }
        run.step("follow", () -> {
            var options = DemuxerOptions.builder().limits(Fuzz.LIMITS).dataReferences(versioned(versions)).build();
            var now = new Instant[]{Instant.parse("2026-01-01T00:00:01.500Z")};
            var dashOptions = DashDemuxerOptions.builder().followLive(true).liveFromFirstSegment(true)
                    .representationSelector(DashDemuxerOptions.RepresentationSelector.lowestBandwidth())
                    .preferredLanguages(List.of("en")).liveStallTimeout(Duration.ofSeconds(1))
                    .clock(() -> now[0]).sleeper(duration -> now[0] = now[0].plus(duration)).build();
            try (var demuxer = DashDemuxer.open(LIVE_DASH_MANIFEST, options, dashOptions)) {
                for (var track : demuxer.tracks()) {
                    demuxer.trackMetadata(track.id());
                    demuxer.trackDisposition(track.id());
                    demuxer.contentProtection(track.id());
                }
                demuxer.representations();
                demuxer.durationMicros();
                drain(run, demuxer, Fuzz.MAX_PACKETS);
                demuxer.eventMessages();
            }
        });
        return run;
    }

    /**
     * {@return a resolver of the files of a live input: each request of a name returns its next version, the last
     * one from then on, a query left out of the name}
     *
     * @param versions the versions of each file, by name
     */
    private static DataReferenceResolver versioned(Map<String, List<byte[]>> versions) {
        var served = new HashMap<String, Integer>();
        return reference -> {
            var location = reference.location();
            var query = location.indexOf('?');
            var name = query < 0 ? location : location.substring(0, query);
            var list = versions.get(name);
            if (list == null) {
                return Optional.empty();
            }
            var index = Math.min(served.merge(name, 1, Integer::sum) - 1, list.size() - 1);
            return Optional.of(MediaSource.of(list.get(index)));
        };
    }

    private static void drain(FuzzRun run, Demuxer demuxer, int limit) throws IOException, MediaException,
            InterruptedException {
        for (var count = 0; count < limit; count++) {
            var packet = demuxer.read();
            if (packet == null) {
                return;
            }
            packet.size();
            run.output();
        }
    }
}
