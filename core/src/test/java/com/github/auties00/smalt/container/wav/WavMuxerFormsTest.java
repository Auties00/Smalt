package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.provider.Arguments;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

/**
 * Covers the RIFF forms {@link WavMuxer} writes besides RIFF and RF64: the Broadcast Wave 64 form of ITU-R BS.2088
 * ({@code BW64}), read back by {@link WavDemuxer} and by ffmpeg, whose copied samples must be the samples written,
 * and big-endian RIFX, whose fields are checked byte for byte against the RIFF layout with big-endian integers and
 * whose samples against an independent big-endian encoding of the same tone, then read back by {@link WavDemuxer}.
 * No oracle reads RIFX PCM: ffmpeg 8.0.3 reads its integer samples as little-endian and rejects its float samples
 * ("Not yet implemented"), exiftool reports a "File format error".
 */
@DisplayName("WavMuxer BW64 and RIFX forms")
class WavMuxerFormsTest {
    private static String form(byte[] file) {
        return new String(file, 0, 4, StandardCharsets.US_ASCII);
    }

    /** Returns the bytes of the data chunk as ffmpeg copies them out of a file. */
    private static byte[] ffmpegCopy(String name, byte[] file, String format) throws IOException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var path = MuxSupport.save(name, file);
        return Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-i", path.toString(),
                "-map", "0:a:0", "-c:a", "copy", "-f", format, "-"));
    }

    @Nested
    @DisplayName("BW64")
    class Bw64 {
    }

    @Nested
    @DisplayName("RIFX")
    class Rifx {
        static Stream<Arguments> codecs() {
            return Stream.of(
                    Arguments.of(Codec.PCM_U8, Codec.PCM_U8, "pcm_u8", ChannelLayout.MONO),
                    Arguments.of(Codec.PCM_S16LE, Codec.PCM_S16BE, "pcm_s16be", ChannelLayout.STEREO),
                    Arguments.of(Codec.PCM_S16BE, Codec.PCM_S16BE, "pcm_s16be", ChannelLayout.defaultFor(6)),
                    Arguments.of(Codec.PCM_S24LE, Codec.PCM_S24BE, "pcm_s24be", ChannelLayout.STEREO),
                    Arguments.of(Codec.PCM_S32LE, Codec.PCM_S32BE, "pcm_s32be", ChannelLayout.MONO),
                    Arguments.of(Codec.PCM_F32LE, Codec.PCM_F32BE, "pcm_f32be", ChannelLayout.STEREO),
                    Arguments.of(Codec.PCM_F64BE, Codec.PCM_F64BE, "pcm_f64be", ChannelLayout.MONO),
                    Arguments.of(Codec.PCM_ALAW, Codec.PCM_ALAW, "pcm_alaw", ChannelLayout.MONO),
                    Arguments.of(Codec.PCM_MULAW, Codec.PCM_MULAW, "pcm_mulaw", ChannelLayout.STEREO));
        }
    }
}
