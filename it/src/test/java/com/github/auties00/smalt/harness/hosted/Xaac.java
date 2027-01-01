package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.track.AudioTrack;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** The sound of an MP4 file as libxaac decodes it, which also reads the sampling rates and frames that ffmpeg refuses. */
final class Xaac {
    private Xaac() {
        throw new AssertionError();
    }

    /**
     * Decodes a file. libxaac takes the packets and not the file, and plays what the file leaves out before the sound: that is cut
     * by what GPAC reads in the file.
     *
     * @param run the run
     * @param file the file
     * @param bits the bits of its output: 24, or 16 for anything but USAC, whose header else says more than it writes
     * @return the sound, to the end of the last packet
     */
    static Pcm decode(CaseRun run, Path file, int bits) throws Exception {
        var directory = Files.createTempDirectory(Scratch.directory("hosted"), "xaac");
        var stream = directory.resolve("in.raw");
        var sizes = directory.resolve("in.txt");
        var output = directory.resolve("out.wav");
        try {
            var bytes = new ByteArrayOutputStream();
            var lines = new StringBuilder();
            var count = 0;
            try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
                var track = demuxer.tracks().stream().filter(AudioTrack.class::isInstance).map(AudioTrack.class::cast).findFirst()
                        .orElseThrow();
                var config = track.codecConfig().orElseThrow();
                bytes.writeBytes(config);
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    if (packet.trackId() == track.id()) {
                        bytes.writeBytes(packet.data());
                        lines.append("-ia_mp4_stsz_size:").append(packet.data().length).append('\n');
                        count++;
                    }
                }
                lines.insert(0, "-dec_info_init:" + config.length + "\n-g_track_count:1\n-ia_mp4_stsz_entries:"
                        + count + "\n");
            }
            Files.write(stream, bytes.toByteArray());
            Files.writeString(sizes, lines);
            run.ask(Oracle.Tool.XAACDEC, "-ifile:" + stream, "-imeta:" + sizes, "-ofile:" + output, "-mp4:1", "-pcmsz:" + bits,
                    "-peak_limiter_off:1");
            var sound = Pcm.wav(output);
            var delay = Listing.delay(run, file);
            run.measure("libxaac.delay", delay);
            var planes = new float[sound.channels()][];
            for (var channel = 0; channel < planes.length; channel++) {
                planes[channel] = Arrays.copyOfRange(sound.planes()[channel], Math.min(delay, sound.frames()), sound.frames());
            }
            return new Pcm(sound.rate(), planes, sound.speakers());
        } finally {
            for (var left : new Path[]{stream, sizes, output, directory}) {
                Files.deleteIfExists(left);
            }
        }
    }
}
