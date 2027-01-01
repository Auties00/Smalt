package com.github.auties00.smalt.testkit.harness;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The warnings of ffmpeg's tools that the file itself, or what the same tool reads in it, contradicts. Each is excused
 * only where its proof holds, so that the same words about another file still break a rule.
 */
public final class Harmless {
    private static final String ESTIMATE = "Estimating duration from bitrate, this may be inaccurate";

    private Harmless() {
        throw new AssertionError();
    }

    /**
     * Returns the warnings that say nothing against a file.
     *
     * @param reading what ffprobe reads in it
     * @param file the file
     * @return the warnings, for {@link Reading#expectQuiet(CaseRun, String, List, List)}
     */
    public static List<String> of(Reading reading, Path file) throws IOException {
        var harmless = new ArrayList<String>();
        var format = String.valueOf(reading.format("format_name"));
        var packets = 0;
        for (var index = 0; index < reading.streams(); index++) {
            packets += reading.packets(index).size();
        }
        if (packets > 0 && packets <= 5) {
            // a format is recognized by several frames in a row, and there are not as many: every one was read
            for (var name : List.of("aac", "mp3", "mpegts", "amr", "ac3", "eac3")) {
                harmless.add("Format " + name + " detected only with low score of 1, misdetection possible!");
            }
            harmless.add("Could not detect TS packet size, defaulting to non-FEC/DVHS");
            harmless.add("stream 0 : no PTS found at end of file, duration not set");
        }
        if (format.equals("aac") || format.equals("amr")) {
            // neither ADTS (ISO/IEC 13818-7 section 6.2) nor AMR (RFC 4867 section 5) has a field for a duration
            harmless.add(ESTIMATE);
        }
        if (reading.streams() == 0 || reading.text(0, "codec_name") == null) {
            return harmless;
        }
        var codec = reading.text(0, "codec_name");
        var played = Math.round(reading.packets(0).stream().mapToDouble(Reading.Packet::duration).sum()
                * reading.value(0, "sample_rate"));
        if (played == 0 && codec.endsWith("ac3")) {
            // ffprobe gives no duration to a frame it sees no second of: 1536 samples (ETSI TS 102 366)
            played = 1536L * packets;
        }
        if (format.equals("caf") && codec.startsWith("pcm") && Math.abs(played - reading.value(0, "duration")
                * reading.value(0, "sample_rate")) <= 1) {
            // the data chunk says it: the estimate is as long as the samples
            harmless.add(ESTIMATE);
        }
        if (format.equals("caf") && codec.startsWith("pcm") && packets > 0 && openCaf(file)) {
            // the sound lasts to the end of the file and says no size, so ffmpeg asks for a full packet there and calls the
            // rest corrupt: of its own file too, once the size is taken out. Of no other packet, and only if no byte is left
            var last = "Packet corrupt (stream = 0, dts = " + Math.round(reading.packets(0).getLast().dts() * reading.value(0,
                    "sample_rate")) + ")";
            if (reading.warnings().stream().filter(line -> line.contains("Packet corrupt")).allMatch(line -> line.contains(last))) {
                harmless.add(last);
                harmless.add("corrupt input packet in stream 0");
            }
        }
        if (format.equals("wav") && !codec.startsWith("pcm") && fact(file) == played) {
            // the fact chunk counts the samples that a decoder gives, and ffprobe reads as many
            harmless.add("ignoring wrong sample_count 0");
            harmless.add(ESTIMATE);
        }
        if (format.equals("wav") && codec.startsWith("wma")) {
            // ffmpeg says it of its own files too, which have a fact chunk
            harmless.add(ESTIMATE);
        }
        for (var index = 0; index < reading.streams(); index++) {
            if ((format.equals("caf") || format.contains("mp4")) && "flac".equals(reading.text(index, "codec_name"))) {
                // the magic cookie and the dfLa box hold the metadata blocks of the stream, of which only the first is
                // needed to decode
                harmless.add("non-STREAMINFO FLACMetadataBlock(s) ignored");
            }
            if ("ttml".equals(reading.text(index, "codec_name"))) {
                // it names the codec and has no decoder of it
                harmless.add("Unsupported codec with id 94232 for input stream " + index);
            }
            var tag = reading.text(index, "codec_tag_string");
            if ("text".equals(tag) && !reading.chapters().isEmpty() || "AV01".equals(tag)) {
                // the track with the titles of the chapters, and AV1 by its registration in a transport stream
                harmless.add("Unsupported codec with id 98314 for input stream " + index);
            }
        }
        return harmless;
    }

    /**
     * {@return whether the sound of a CAF file has no size, which then lasts to the end of the file (Apple's specification of
     * the data chunk), and ends there behind a whole packet}
     */
    static boolean openCaf(Path file) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        var packet = 0;
        for (var position = 8; position + 12 <= data.capacity(); ) {
            var size = data.getLong(position + 4);
            if (data.getInt(position) == 0x64657363) {
                packet = data.getInt(position + 12 + 16);
            } else if (data.getInt(position) == 0x64617461) {
                return size == -1 && packet > 0 && (data.capacity() - position - 16) % packet == 0;
            }
            if (size < 0 || size > data.capacity()) {
                return false;
            }
            position += 12 + (int) size;
        }
        return false;
    }

    /** {@return the sample count of the fact chunk of a WAV, or -1 without one} */
    public static int fact(Path file) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        for (var position = 12; position + 12 <= data.capacity(); position += 8 + data.getInt(position + 4)
                + (data.getInt(position + 4) & 1)) {
            if (data.getInt(position) == 0x74636166) {
                return data.getInt(position + 8);
            }
        }
        return -1;
    }
}
