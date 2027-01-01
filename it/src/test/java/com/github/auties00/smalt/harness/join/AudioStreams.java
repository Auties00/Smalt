package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.Packet;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/** The table of audio streams: codec x coding tools, each with the pre-roll its format defines. */
final class AudioStreams {
    /** Music-like content with transients and noise, so that encoders switch blocks and use all of their tools. */
    private static final String SIGNAL = "aevalsrc=0.25*sin(2*PI*440*t)"
            + "+0.15*sin(2*PI*3100*t)*gt(mod(t\\,0.37)\\,0.3)"
            + "+0.05*random(1):s=%d:d=4";

    /** Finds the first packet with exact output when decoding starts at one, or after the loss of the one before. */
    @FunctionalInterface
    interface Preroll {
        int first(List<Packet> packets, int start);
    }

    /** How the output after the pre-roll compares with that of a decode from the start. */
    enum Recovery {
        /** Bit for bit: the format's state reaches back no further than its pre-roll. */
        EXACT,
        /** Bit for bit, and nothing of the packets before is needed at all. */
        INDEPENDENT,
        /** The state fades or a noise generator runs on, so an outside decoder shows how close it must be. */
        CONVERGING
    }

    /**
     * One row of the table.
     *
     * @param codec the codec
     * @param name the coding tools
     * @param recipe the file
     * @param extension the container the outside decoder reads its packets from
     * @param decoder the outside decoder
     * @param recovery what the output after the pre-roll must be
     * @param preroll the pre-roll
     * @param loss makes of a packet the one that has the outside decoder conceal it, or {@code null} when nothing of a
     *        packet is remembered longer than the pre-roll, so that a decoder without the packet is a fair measure
     * @param settled the seconds after the pre-roll from which on two decoders that got the same packets agree
     */
    record Sound(String codec, String name, Recipe recipe, String extension, String decoder, Recovery recovery,
                 Preroll preroll, UnaryOperator<byte[]> loss, int settled) {
        Sound(String codec, String name, Recipe recipe, String extension, String decoder, Recovery recovery,
              Preroll preroll) {
            this(codec, name, recipe, extension, decoder, recovery, preroll, null, 0);
        }
    }

    private AudioStreams() {
        throw new AssertionError();
    }

    static List<Case<Sound>> cases() {
        return all().stream().map(sound -> new Case<>(sound.codec(), sound.name(), sound)).toList();
    }

    static List<Sound> all() {
        var rows = new ArrayList<Sound>();
        // ISO/IEC 14496-3: the inverse MDCT of a frame overlaps the frame before it, and nothing else reaches back
        Preroll overlap = (packets, start) -> start + 1;
        Preroll none = (packets, start) -> start;
        rows.add(new Sound("aac", "no-noise-substitution", coded("m4a", 44_100, "-ac", "2", "-c:a", "aac", "-aac_pns",
                "0"), "m4a", "aac", Recovery.EXACT, overlap));
        rows.add(new Sound("aac", "defaults", coded("m4a", 44_100, "-ac", "2", "-c:a", "aac"), "m4a", "aac",
                Recovery.CONVERGING, time(0.08)));
        // ISO/IEC 14496-3, 4.5.2.8: the band replication starts with its header, which comes twice a second or so, and
        // what a decoder gives of the high band until then is its own choice
        rows.add(new Sound("aac", "he-v2", Recipe.hosted("aac-CT_DecoderCheck-sbr_i-ps_i.mp4"), "m4a", "aac",
                Recovery.CONVERGING, time(0.08), null, 1));
        // ffmpeg decodes neither the speech coder, the enhanced band replication nor the surround of USAC, and no other
        // decoder of them is at hand: only the frequency domain coder is held to these rules
        rows.add(new Sound("usac", "frequency-domain", Recipe.hosted("iso-23003-3-usac-smoke",
                "compressedMp4/Fd_2_c1_WinTnsMs_0x0c.mp4"), "m4a", "aac", Recovery.CONVERGING,
                AudioStreams::independent));
        rows.add(new Sound("mp3", "defaults", coded("mp3", 44_100, "-ac", "2", "-c:a", "libmp3lame"), "mka", "mp3float",
                Recovery.EXACT, AudioStreams::reservoir));
        rows.add(new Sound("mp3", "8-kbit", coded("mp3", 24_000, "-ac", "1", "-c:a", "libmp3lame", "-b:a", "8k"),
                "mka", "mp3float", Recovery.EXACT, AudioStreams::reservoir));
        // ATSC A/52: the inverse MDCT overlaps the block before; the noise of dithered mantissas is not defined
        rows.add(new Sound("ac3", "defaults", coded("mka", 48_000, "-ac", "2", "-c:a", "ac3"), "mka", "ac3",
                Recovery.CONVERGING, overlap));
        rows.add(new Sound("eac3", "defaults", coded("mka", 48_000, "-ac", "2", "-c:a", "eac3"), "mka", "eac3",
                Recovery.CONVERGING, overlap));
        // RFC 7845, 4.6: the decoder converges within 80 ms. RFC 6716, 3.2.1: a frame without a byte, here in a packet
        // of nothing but the table of contents with one frame (code 0), is a lost one, which libopus conceals
        UnaryOperator<byte[]> empty = data -> new byte[]{(byte) (data[0] & 0xFC)};
        rows.add(new Sound("opus", "music", coded("mka", 48_000, "-ac", "2", "-c:a", "libopus"), "mka", "libopus",
                Recovery.CONVERGING, time(0.08), empty, 0));
        rows.add(new Sound("opus", "speech", coded("mka", 48_000, "-ac", "1", "-c:a", "libopus", "-application",
                "voip", "-b:a", "16k"), "mka", "libopus", Recovery.CONVERGING, time(0.08), empty, 0));
        // Vorbis I, 4.3.8: the output of a packet is the overlap of its window with that of the one before
        rows.add(new Sound("vorbis", "defaults", coded("mka", 44_100, "-ac", "2", "-c:a", "libvorbis"), "mka",
                "libvorbis", Recovery.EXACT, overlap));
        // no specification names a pre-roll: that of Opus, whose speech coder predicts in the same way. RFC 4867, 5.3:
        // a frame of type 15 without data has the reference decoder conceal it
        rows.add(new Sound("amr", "narrow-band", coded("3gp", 8_000, "-ac", "1", "-c:a", "libopencore_amrnb", "-b:a",
                "12.2k"), "3gp", "libopencore_amrnb", Recovery.CONVERGING, time(0.08), data -> new byte[]{0x7C},
                0));
        rows.add(new Sound("flac", "defaults", coded("mka", 44_100, "-ac", "2", "-c:a", "flac"), "mka", "flac",
                Recovery.INDEPENDENT, none));
        rows.add(new Sound("alac", "defaults", coded("m4a", 44_100, "-ac", "2", "-c:a", "alac"), "m4a", "alac",
                Recovery.INDEPENDENT, none));
        rows.add(new Sound("pcm", "16-bit", coded("mka", 44_100, "-ac", "2", "-c:a", "pcm_s16le"), "mka", "pcm_s16le",
                Recovery.INDEPENDENT, none));
        return List.copyOf(rows);
    }

    private static Recipe coded(String extension, int rate, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", SIGNAL.formatted(rate)));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    /** A pre-roll of a length in seconds, one packet at least. */
    private static Preroll time(double seconds) {
        return (packets, start) -> {
            var index = start + 1;
            // the timestamps are those of AudioFaults.packets, in samples
            while (index < packets.size() && packets.get(index).pts() - packets.get(start).pts()
                    < seconds * AudioFaults.RATE_UNIT) {
                index++;
            }
            return index;
        };
    }

    /**
     * The pre-roll of USAC: ISO/IEC 23003-3 has a decoder start at an access unit whose first bit,
     * {@code usacIndependencyFlag}, is set; its inverse MDCT overlaps the unit before it.
     */
    private static int independent(List<Packet> packets, int start) {
        for (var index = start; index < packets.size(); index++) {
            if (packets.get(index).data()[0] < 0) {
                return index + 1;
            }
        }
        return packets.size();
    }

    /**
     * The pre-roll of MPEG audio layer III: the main data of a frame starts up to 511 bytes back (255 in the low
     * sampling frequencies), in the frames before it, and its hybrid synthesis overlaps the granule before it.
     */
    private static int reservoir(List<Packet> packets, int start) {
        var bytes = 0;
        for (var index = start; index < packets.size(); index++) {
            var data = packets.get(index).data();
            var high = (data[1] & 8) != 0;
            if (bytes >= (high ? 511 : 255)) {
                // of the one granule of a low frequency frame the synthesis filterbank still remembers the overlap
                return index + (high ? 1 : 2);
            }
            var mono = (data[3] >> 6 & 3) == 3;
            var side = high ? mono ? 17 : 32 : mono ? 9 : 17;
            bytes += data.length - 4 - side - ((data[1] & 1) == 0 ? 2 : 0);
        }
        return packets.size();
    }
}
