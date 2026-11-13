/* Ports libopus 1.6.1 (src/opus_decoder.c) with the bandwidth extension fixes of libopus commits 228a0f8 and
   a186a19. Copyright Xiph.Org Foundation and Skype Limited; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.audio.opus.internal;

import com.github.auties00.smalt.audio.opus.internal.celt.CeltDecoder;
import com.github.auties00.smalt.audio.opus.internal.celt.MathOps;
import com.github.auties00.smalt.audio.opus.internal.celt.RangeDecoder;
import com.github.auties00.smalt.audio.opus.internal.dnn.Dred;
import com.github.auties00.smalt.audio.opus.internal.dnn.LpcnetPlc;
import com.github.auties00.smalt.audio.opus.internal.dnn.Osce;
import com.github.auties00.smalt.audio.opus.internal.dnn.OsceBwe;
import com.github.auties00.smalt.audio.opus.internal.silk.SilkDecControl;
import com.github.auties00.smalt.audio.opus.internal.silk.SilkDecoder;

import static com.github.auties00.smalt.audio.opus.internal.OpusDefines.*;

/**
 * Decodes one Opus elementary stream: the SILK, CELT and hybrid frames of RFC 6716, the
 * transitions between them, and packet-loss concealment.
 *
 * <p>The decoder runs natively at 8, 12, 16, 24 or 48 kHz with one or two output channels and
 * produces interleaved float samples nominally in {@code [-1, 1]}. It never throws on packet
 * content: an invalid packet yields a negative {@code OPUS_*} error code.
 *
 * <p>A complexity of at least 5 ({@link #setComplexity}) puts the decoder in deep PLC mode for good: from then on it
 * behaves as libopus 1.6.1 built with {@code --enable-dred --enable-osce}, concealing with the deep PLC, decoding
 * DRED ({@link #decodeDred}, the standardized DRED of draft-ietf-mlcodec-opus-dred) and, at complexity 6 and 7 or
 * more, enhancing 16 kHz SILK speech with LACE and NoLACE.
 * Below it the decoder behaves as the build without them. With {@link #setOsceBwe} at a complexity of at least 4 and
 * 48 kHz output, it behaves as that build (whose {@code --enable-osce} includes {@code ENABLE_OSCE_BWE}) with
 * {@code OPUS_SET_OSCE_BWE(1)}, plus two fixes libopus made after 1.6.1: a CELT-only frame clears the extended
 * mode (commit 228a0f8; 1.6.1 keeps the mode of the last SILK frame and skips the CELT decode of every CELT-only
 * frame that follows an extended one, losing the range decoder's synchronization), and a
 * reset of the decoder or of its SILK layer resets the extension (commit a186a19).
 *
 * @implNote This implementation allocates the stack buffers of {@code opus_decode_frame} once per decoder; the single
 * level of recursion {@code opus_decode_frame} performs for mode transitions never uses a buffer its caller holds.
 */
public final class OpusStreamDecoder {
    /**
     * The number of output channels.
     */
    final int channels;

    /**
     * The output sampling rate in hertz.
     */
    final int Fs;

    /**
     * The control structure shared with the SILK decoder.
     */
    private final SilkDecControl DecControl = new SilkDecControl();

    /**
     * The output gain in Q8 dB.
     */
    private int decode_gain;

    /**
     * The SILK decoder.
     */
    private final SilkDecoder silk_dec;

    /**
     * The CELT decoder.
     */
    private final CeltDecoder celt_dec;

    /**
     * The number of coded channels of the current packet.
     */
    private int stream_channels;

    /**
     * The audio bandwidth of the current packet.
     */
    private int bandwidth;

    /**
     * The coding mode of the current packet.
     */
    private int mode;

    /**
     * The coding mode of the previous frame, or {@code 0} before the first frame.
     */
    private int prev_mode;

    /**
     * The frame size of the current packet in samples.
     */
    private int frame_size;

    /**
     * Whether the previous frame ended with a SILK-to-CELT redundancy frame.
     */
    private boolean prev_redundancy;

    /**
     * The number of samples produced by the last decode call.
     */
    private int last_packet_duration;

    /**
     * The soft-clipping continuation state of each channel.
     */
    private final float[] softclip_mem = new float[2];

    /**
     * The final range of the last decoded packet, unsigned.
     */
    private int rangeFinal;

    /**
     * The range decoder shared by SILK and CELT within a frame.
     */
    private final RangeDecoder dec = new RangeDecoder();

    /**
     * The SILK output of a frame ({@code pcm_silk}).
     */
    private final short[] pcm_silk;

    /**
     * The concealed audio used to cross-fade a mode transition ({@code pcm_transition}).
     */
    private final float[] pcm_transition;

    /**
     * The decoded 5 ms redundancy frame ({@code redundant_audio}).
     */
    private final float[] redundant_audio;

    /**
     * The number of samples of SILK output reported by one SILK decode call.
     */
    private final int[] silk_frame_size = new int[1];

    /**
     * The decoder complexity, from 0 to 10.
     */
    private int complexity;

    /**
     * The deep PLC, or {@code null} until the decoder enters deep PLC mode.
     */
    private LpcnetPlc lpcnet;

    /**
     * Whether the decoder behaves as the reference built with {@code ENABLE_QEXT}.
     */
    private final boolean qext;

    /**
     * Whether the padding extensions of the packets are ignored ({@code ignore_extensions}).
     */
    private boolean ignore_extensions;

    /**
     * The iterator over the padding extensions of the packet being decoded ({@code iter}).
     */
    private final OpusExtensions.Iterator iter = new OpusExtensions.Iterator();

    /**
     * The iterator position before the last extension search ({@code iter_copy}).
     */
    private final OpusExtensions.Iterator iterCopy = new OpusExtensions.Iterator();

    /**
     * The quality extension payload of the frame being decoded ({@code ext}).
     */
    private final OpusExtensions.Extension ext = new OpusExtensions.Extension();

    /**
     * Creates a decoder ({@code opus_decoder_init}) of the build without the quality extension.
     *
     * @param Fs       the output sampling rate: 8000, 12000, 16000, 24000 or 48000
     * @param channels the number of output channels: 1 or 2
     * @throws IllegalArgumentException if a parameter is out of range
     */
    public OpusStreamDecoder(int Fs, int channels) {
        this(Fs, channels, false);
    }

    /**
     * Creates a decoder ({@code opus_decoder_init}), behaving as the reference built with {@code ENABLE_QEXT} when
     * {@code qext} is set: it then decodes the quality extension payload of each CELT frame (extension id 124), and
     * 96000 Hz is available, which always behaves so.
     *
     * @param Fs       the output sampling rate: 8000, 12000, 16000, 24000, 48000 or 96000
     * @param channels the number of output channels: 1 or 2
     * @param qext     whether to behave as the quality extension build
     * @throws IllegalArgumentException if a parameter is out of range
     */
    public OpusStreamDecoder(int Fs, int channels, boolean qext) {
        if ((Fs != 96000 && Fs != 48000 && Fs != 24000 && Fs != 16000 && Fs != 12000 && Fs != 8000)
                || (channels != 1 && channels != 2)) {
            throw new IllegalArgumentException("invalid Opus decoder configuration: " + Fs + " Hz, " + channels + " channels");
        }
        this.qext = qext || Fs == 96000;
        this.stream_channels = this.channels = channels;
        this.Fs = Fs;
        DecControl.API_sampleRate = Fs;
        DecControl.nChannelsAPI = channels;
        silk_dec = new SilkDecoder();
        celt_dec = new CeltDecoder(Fs, channels, this.qext);
        prev_mode = 0;
        frame_size = Fs / 400;
        var maxFrame = Fs / 25 * 3;
        pcm_silk = new short[maxFrame * channels];
        pcm_transition = new float[Fs / 200 * channels];
        redundant_audio = new float[Fs / 200 * channels];
        pcm_int16 = new float[maxFrame * channels];
    }

    /**
     * Returns the output sampling rate.
     *
     * @return the rate in hertz
     */
    public int sampleRate() {
        return Fs;
    }

    /**
     * Returns whether the decoder behaves as the reference built with {@code ENABLE_QEXT}.
     *
     * @return {@code true} if it decodes the quality extension
     */
    public boolean qext() {
        return qext;
    }

    /**
     * Sets whether the padding extensions of the packets are ignored, the quality extension among them
     * ({@code OPUS_SET_IGNORE_EXTENSIONS}).
     *
     * @param value {@code true} to decode only the main layer
     */
    public void setIgnoreExtensions(boolean value) {
        ignore_extensions = value;
    }

    /**
     * Sets whether the CELT layer undoes the phase inversion of intensity-coded stereo bands
     * ({@code OPUS_SET_PHASE_INVERSION_DISABLED}). A mono decoder starts with it disabled, a stereo one enabled.
     *
     * @param value {@code true} to decode intensity-coded bands without the inversion
     */
    public void setPhaseInversionDisabled(boolean value) {
        celt_dec.setPhaseInversionDisabled(value);
    }

    /**
     * Returns whether the padding extensions of the packets are ignored ({@code OPUS_GET_IGNORE_EXTENSIONS}).
     *
     * @return {@code true} if they are
     */
    public boolean ignoreExtensions() {
        return ignore_extensions;
    }

    /**
     * Returns the number of output channels.
     *
     * @return the channel count
     */
    public int channels() {
        return channels;
    }

    /**
     * Sets the output gain ({@code OPUS_SET_GAIN}).
     *
     * @param value the gain in Q8 dB, between -32768 and 32767
     * @throws IllegalArgumentException if the value is out of range
     */
    public void setGain(int value) {
        if (value < -32768 || value > 32767) {
            throw new IllegalArgumentException("gain out of range: " + value);
        }
        decode_gain = value;
    }

    /**
     * Returns the final range of the last decoded packet ({@code OPUS_GET_FINAL_RANGE}).
     *
     * @return the unsigned 32-bit final range
     */
    public int finalRange() {
        return rangeFinal;
    }

    /**
     * Returns the number of samples the last decode call produced
     * ({@code OPUS_GET_LAST_PACKET_DURATION}).
     *
     * @return the sample count per channel
     */
    public int lastPacketDuration() {
        return last_packet_duration;
    }

    /**
     * Returns the pitch period of the last decoded frame ({@code OPUS_GET_PITCH}).
     *
     * @return the pitch in samples at 48 kHz
     */
    public int pitch() {
        if (prev_mode == MODE_CELT_ONLY) {
            return celt_dec.getPitch();
        }
        return DecControl.prevPitchLag;
    }

    /**
     * Sets the decoder complexity ({@code OPUS_SET_COMPLEXITY}); a value of at least 5 puts the decoder in deep
     * PLC mode for the rest of its life.
     *
     * @param value the complexity, from 0 to 10: 5 enables the deep PLC, 6 the LACE enhancer and 7 or more NoLACE
     * @throws IllegalArgumentException if the value is out of range
     * @throws IllegalStateException if a neural model cannot be loaded
     */
    public void setComplexity(int value) {
        if (value < 0 || value > 10) {
            throw new IllegalArgumentException("complexity out of range: " + value);
        }
        complexity = value;
        if (value >= 5 && lpcnet == null) {
            lpcnet = new LpcnetPlc();
            silk_dec.enableDnn();
        }
        celt_dec.setDeepPlc(lpcnet != null, value);
    }

    /**
     * {@return the decoder complexity ({@code OPUS_GET_COMPLEXITY})}
     */
    public int complexity() {
        return complexity;
    }

    /**
     * Enables or disables the OSCE bandwidth extension ({@code OPUS_SET_OSCE_BWE}): at a complexity of at least 4
     * and an output rate of 48 kHz, wideband SILK-only frames and their concealment are extended to fullband by
     * the BBWENet network instead of being resampled, cross-faded over 10 ms when the extension starts or stops.
     * Off by default.
     *
     * @param enabled whether to extend
     */
    public void setOsceBwe(boolean enabled) {
        DecControl.enable_osce_bwe = enabled;
    }

    /**
     * {@return whether the OSCE bandwidth extension is enabled ({@code OPUS_GET_OSCE_BWE})}
     */
    public boolean osceBwe() {
        return DecControl.enable_osce_bwe;
    }

    /**
     * {@return whether the decoder is in deep PLC mode}
     */
    public boolean deepPlc() {
        return lpcnet != null;
    }

    /**
     * Resets the decoder to its freshly created state, keeping the configuration
     * ({@code OPUS_RESET_STATE}).
     */
    public void reset() {
        stream_channels = channels;
        bandwidth = 0;
        mode = 0;
        prev_mode = 0;
        frame_size = Fs / 400;
        prev_redundancy = false;
        last_packet_duration = 0;
        softclip_mem[0] = 0;
        softclip_mem[1] = 0;
        rangeFinal = 0;
        celt_dec.resetState();
        silk_dec.resetDecoder();
        DecControl.prev_osce_extended_mode = OsceBwe.MODE_CELT_ONLY;
        if (lpcnet != null) {
            lpcnet.reset();
        }
    }

    /**
     * Cross-fades two signals with the squared CELT window ({@code smooth_fade}).
     *
     * @param in1      the fading-out signal
     * @param in1Off   the index of its first sample
     * @param in2      the fading-in signal
     * @param in2Off   the index of its first sample
     * @param out      receives the cross-fade, may alias an input
     * @param outOff   the index of the first output sample
     * @param overlap  the number of samples per channel
     * @param channels the number of interleaved channels
     * @param window   the CELT window at 48 kHz
     * @param Fs       the sampling rate of the signals
     */
    private static void smoothFade(float[] in1, int in1Off, float[] in2, int in2Off, float[] out, int outOff,
                                   int overlap, int channels, float[] window, int Fs) {
        // At 96 kHz the increment is 0, as in libopus 1.6.1: every sample takes the first window weight.
        var inc = 48000 / Fs;
        for (var c = 0; c < channels; c++) {
            for (var i = 0; i < overlap; i++) {
                var w = window[i * inc] * window[i * inc];
                out[outOff + i * channels + c] = w * in2[in2Off + i * channels + c]
                        + (1.0f - w) * in1[in1Off + i * channels + c];
            }
        }
    }

    /**
     * Decodes one frame, or conceals one when {@code data} is {@code null}
     * ({@code opus_decode_frame}).
     *
     * @param data       the buffer holding the frame payload, or {@code null} to conceal
     * @param dataOff    the index of the first payload byte
     * @param len        the payload length
     * @param pcm        receives the interleaved samples
     * @param pcmOff     the index of the first output sample
     * @param frameSize  the number of samples per channel available in {@code pcm}
     * @param decodeFec  whether to decode the in-band FEC of the frame instead of the frame
     * @return the number of samples per channel produced, or a negative error code
     */
    private int decodeFrame(byte[] data, int dataOff, int len, float[] pcm, int pcmOff, int frameSize, boolean decodeFec) {
        return decodeFrame(data, dataOff, len, pcm, pcmOff, frameSize, decodeFec, null, 0, 0);
    }

    /**
     * Decodes one frame with its quality extension payload, or conceals one when {@code data} is {@code null}
     * ({@code opus_decode_frame} of the {@code ENABLE_QEXT} build).
     *
     * @param data       the buffer holding the frame payload, or {@code null} to conceal
     * @param dataOff    the index of the first payload byte
     * @param len        the payload length
     * @param pcm        receives the interleaved samples
     * @param pcmOff     the index of the first output sample
     * @param frameSize  the number of samples per channel available in {@code pcm}
     * @param decodeFec  whether to decode the in-band FEC of the frame instead of the frame
     * @param qextData   the buffer holding the extension payload of the frame, or {@code null} for none
     * @param qextOff    the index of the first extension payload byte
     * @param qextLen    the extension payload length
     * @return the number of samples per channel produced, or a negative error code
     */
    private int decodeFrame(byte[] data, int dataOff, int len, float[] pcm, int pcmOff, int frameSize,
                            boolean decodeFec, byte[] qextData, int qextOff, int qextLen) {
        var silk_ret = 0;
        var celt_ret = 0;
        var F20 = Fs / 50;
        var F10 = F20 >> 1;
        var F5 = F10 >> 1;
        var F2_5 = F5 >> 1;
        var transition = false;
        var redundancy = false;
        var redundancy_bytes = 0;
        var celt_to_silk = false;
        var redundant_rng = 0;
        if (frameSize < F2_5) {
            return OPUS_BUFFER_TOO_SMALL;
        }
        frameSize = Math.min(frameSize, Fs / 25 * 3);
        if (len <= 1) {
            data = null;
            frameSize = Math.min(frameSize, frame_size);
        }
        int audiosize;
        int mode;
        int bandwidth;
        if (data != null) {
            audiosize = frame_size;
            mode = this.mode;
            bandwidth = this.bandwidth;
            dec.init(data, dataOff, len);
        } else {
            audiosize = frameSize;
            mode = prev_redundancy ? MODE_CELT_ONLY : prev_mode;
            bandwidth = 0;
            if (mode == 0) {
                for (var i = 0; i < audiosize * channels; i++) {
                    pcm[pcmOff + i] = 0;
                }
                return audiosize;
            }
            if (audiosize > F20) {
                do {
                    var ret = decodeFrame(null, 0, 0, pcm, pcmOff, Math.min(audiosize, F20), false);
                    if (ret < 0) {
                        return ret;
                    }
                    pcmOff += ret * channels;
                    audiosize -= ret;
                } while (audiosize > 0);
                return frameSize;
            } else if (audiosize < F20) {
                if (audiosize > F10) {
                    audiosize = F10;
                } else if (mode != MODE_SILK_ONLY && audiosize > F5 && audiosize < F10) {
                    audiosize = F5;
                }
            }
        }
        if (data != null && prev_mode > 0 && (
                (mode == MODE_CELT_ONLY && prev_mode != MODE_CELT_ONLY && !prev_redundancy)
                        || (mode != MODE_CELT_ONLY && prev_mode == MODE_CELT_ONLY))) {
            transition = true;
        }
        if (transition && mode == MODE_CELT_ONLY) {
            decodeFrame(null, 0, 0, pcm_transition, 0, Math.min(F5, audiosize), false);
        }
        if (audiosize > frameSize) {
            return OPUS_BAD_ARG;
        } else {
            frameSize = audiosize;
        }
        if (mode != MODE_CELT_ONLY) {
            if (prev_mode == MODE_CELT_ONLY) {
                silk_dec.resetDecoder();
            }
            DecControl.payloadSize_ms = Math.max(10, 1000 * audiosize / Fs);
            if (data != null) {
                DecControl.nChannelsInternal = stream_channels;
                if (mode == MODE_SILK_ONLY) {
                    if (bandwidth == OPUS_BANDWIDTH_NARROWBAND) {
                        DecControl.internalSampleRate = 8000;
                    } else if (bandwidth == OPUS_BANDWIDTH_MEDIUMBAND) {
                        DecControl.internalSampleRate = 12000;
                    } else {
                        DecControl.internalSampleRate = 16000;
                    }
                } else {
                    DecControl.internalSampleRate = 16000;
                }
            }
            DecControl.enable_deep_plc = complexity >= 5;
            DecControl.osce_method = complexity >= 7 ? Osce.METHOD_NOLACE
                    : complexity >= 6 ? Osce.METHOD_LACE : Osce.METHOD_NONE;
            if (complexity >= 4 && DecControl.enable_osce_bwe && Fs == 48000
                    && DecControl.internalSampleRate == 16000 && (mode == MODE_SILK_ONLY || data == null)) {
                DecControl.osce_extended_mode = OsceBwe.MODE_SILK_BBWE;
            } else {
                DecControl.osce_extended_mode = mode == MODE_SILK_ONLY ? OsceBwe.MODE_SILK_ONLY
                        : OsceBwe.MODE_HYBRID;
            }
            if (prev_mode == MODE_CELT_ONLY) {
                DecControl.prev_osce_extended_mode = OsceBwe.MODE_CELT_ONLY;
            }
            var lost_flag = data == null ? 1 : 2 * (decodeFec ? 1 : 0);
            var decoded_samples = 0;
            var pcmPtr = 0;
            do {
                var first_frame = decoded_samples == 0 ? 1 : 0;
                silk_ret = silk_dec.decode(DecControl, lost_flag, first_frame, dec, pcm_silk, pcmPtr, silk_frame_size,
                        lpcnet);
                if (silk_ret != 0) {
                    if (lost_flag != 0) {
                        silk_frame_size[0] = frameSize;
                        for (var i = 0; i < frameSize * channels; i++) {
                            pcm_silk[pcmPtr + i] = 0;
                        }
                    } else {
                        return OPUS_INTERNAL_ERROR;
                    }
                }
                pcmPtr += silk_frame_size[0] * channels;
                decoded_samples += silk_frame_size[0];
            } while (decoded_samples < frameSize);
            for (var i = 0; i < frameSize * channels; i++) {
                pcm[pcmOff + i] = (1.f / 32768.f) * pcm_silk[i];
            }
        } else {
            DecControl.osce_extended_mode = OsceBwe.MODE_CELT_ONLY;
        }
        var start_band = 0;
        if (!decodeFec && mode != MODE_CELT_ONLY && data != null
                && dec.tell() + 17 + 20 * (mode == MODE_HYBRID ? 1 : 0) <= 8 * len) {
            if (mode == MODE_HYBRID) {
                redundancy = dec.decBitLogp(12) != 0;
            } else {
                redundancy = true;
            }
            if (redundancy) {
                celt_to_silk = dec.decBitLogp(1) != 0;
                redundancy_bytes = mode == MODE_HYBRID
                        ? dec.decUint(256) + 2
                        : len - ((dec.tell() + 7) >> 3);
                len -= redundancy_bytes;
                if (len * 8 < dec.tell()) {
                    len = 0;
                    redundancy_bytes = 0;
                    redundancy = false;
                }
                dec.storage -= redundancy_bytes;
            }
        }
        if (mode != MODE_CELT_ONLY) {
            start_band = 17;
        }
        if (redundancy) {
            transition = false;
        }
        if (transition && mode != MODE_CELT_ONLY) {
            decodeFrame(null, 0, 0, pcm_transition, 0, Math.min(F5, audiosize), false);
        }
        if (bandwidth != 0) {
            var endband = switch (bandwidth) {
                case OPUS_BANDWIDTH_NARROWBAND -> 13;
                case OPUS_BANDWIDTH_MEDIUMBAND, OPUS_BANDWIDTH_WIDEBAND -> 17;
                case OPUS_BANDWIDTH_SUPERWIDEBAND -> 19;
                default -> 21;
            };
            celt_dec.setEndBand(endband);
        }
        celt_dec.setChannels(stream_channels);
        if (redundancy && celt_to_silk) {
            celt_dec.setStartBand(0);
            celt_dec.decodeWithEc(data, dataOff + len, redundancy_bytes, redundant_audio, 0, F5, null, 0);
            redundant_rng = celt_dec.getFinalRange();
        }
        celt_dec.setStartBand(start_band);
        if (mode != MODE_SILK_ONLY && DecControl.osce_extended_mode != OsceBwe.MODE_SILK_BBWE) {
            var celt_frame_size = Math.min(F20, frameSize);
            if (mode != prev_mode && prev_mode > 0 && !prev_redundancy) {
                celt_dec.resetState();
            }
            celt_ret = celt_dec.decodeWithEc(decodeFec ? null : data, dataOff, len, pcm, pcmOff, celt_frame_size, dec,
                    mode != MODE_CELT_ONLY ? 1 : 0, lpcnet, qextData, qextOff, qextLen);
            rangeFinal = celt_dec.getFinalRange();
        } else {
            if (prev_mode == MODE_HYBRID && !(redundancy && celt_to_silk && prev_redundancy)) {
                celt_dec.setStartBand(0);
                celt_dec.decodeWithEc(SILENCE, 0, 2, pcm, pcmOff, F2_5, null, 1);
            }
            rangeFinal = dec.rng;
        }
        var window = celt_dec.getMode().window;
        if (redundancy && !celt_to_silk) {
            celt_dec.resetState();
            celt_dec.setStartBand(0);
            celt_dec.decodeWithEc(data, dataOff + len, redundancy_bytes, redundant_audio, 0, F5, null, 0);
            redundant_rng = celt_dec.getFinalRange();
            smoothFade(pcm, pcmOff + channels * (frameSize - F2_5), redundant_audio, channels * F2_5,
                    pcm, pcmOff + channels * (frameSize - F2_5), F2_5, channels, window, Fs);
        }
        if (redundancy && celt_to_silk && (prev_mode != MODE_SILK_ONLY || prev_redundancy)) {
            for (var c = 0; c < channels; c++) {
                for (var i = 0; i < F2_5; i++) {
                    pcm[pcmOff + channels * i + c] = redundant_audio[channels * i + c];
                }
            }
            smoothFade(redundant_audio, channels * F2_5, pcm, pcmOff + channels * F2_5,
                    pcm, pcmOff + channels * F2_5, F2_5, channels, window, Fs);
        }
        if (transition) {
            if (audiosize >= F5) {
                for (var i = 0; i < channels * F2_5; i++) {
                    pcm[pcmOff + i] = pcm_transition[i];
                }
                smoothFade(pcm_transition, channels * F2_5, pcm, pcmOff + channels * F2_5,
                        pcm, pcmOff + channels * F2_5, F2_5, channels, window, Fs);
            } else {
                smoothFade(pcm_transition, 0, pcm, pcmOff, pcm, pcmOff, F2_5, channels, window, Fs);
            }
        }
        if (decode_gain != 0) {
            var gain = MathOps.celtExp2(6.48814081e-4f * decode_gain);
            for (var i = 0; i < frameSize * channels; i++) {
                pcm[pcmOff + i] = pcm[pcmOff + i] * gain;
            }
        }
        if (len <= 1) {
            rangeFinal = 0;
        } else {
            rangeFinal ^= redundant_rng;
        }
        prev_mode = mode;
        prev_redundancy = redundancy && !celt_to_silk;
        return celt_ret < 0 ? celt_ret : audiosize;
    }

    /**
     * The padding extension id of the quality extension payload ({@code QEXT_EXTENSION_ID}).
     */
    private static final int QEXT_EXTENSION_ID = 124;

    /**
     * The two-byte CELT frame that decodes to silence, used to fade out the CELT overlap on a
     * hybrid-to-SILK transition.
     */
    private static final byte[] SILENCE = {(byte) 0xFF, (byte) 0xFF};

    /**
     * Decodes one packet, or conceals {@code frameSize} samples when {@code len} is zero
     * ({@code opus_decode_native}).
     *
     * @param data          the buffer holding the packet, or {@code null} to conceal
     * @param dataOff       the index of the table-of-contents byte
     * @param len           the packet length, or {@code 0} to conceal
     * @param pcm           receives the interleaved samples
     * @param pcmOff        the index of the first output sample
     * @param frameSize     the number of samples per channel available in {@code pcm}; when
     *                      concealing, the number to produce, a multiple of 2.5 ms
     * @param decodeFec     whether to decode the in-band FEC data instead of the packet
     * @param selfDelimited whether the packet uses self-delimited framing
     * @param packetOffset  receives the number of bytes the packet occupies at index 0, or
     *                      {@code null}
     * @param softClip      whether to soft-clip the output
     * @return the number of samples per channel produced, or a negative error code
     */
    public int decodeNative(byte[] data, int dataOff, int len, float[] pcm, int pcmOff, int frameSize,
                            boolean decodeFec, boolean selfDelimited, int[] packetOffset, boolean softClip) {
        return decodeNative(data, dataOff, len, pcm, pcmOff, frameSize, decodeFec, selfDelimited, packetOffset,
                softClip, null, 0);
    }

    /**
     * Decodes one packet, or conceals {@code frameSize} samples when {@code len} is zero, optionally from DRED
     * features ({@code opus_decode_native}).
     *
     * @param data          the buffer holding the packet, or {@code null} to conceal
     * @param dataOff       the index of the table-of-contents byte
     * @param len           the packet length, or {@code 0} to conceal
     * @param pcm           receives the interleaved samples
     * @param pcmOff        the index of the first output sample
     * @param frameSize     the number of samples per channel available in {@code pcm}; when
     *                      concealing, the number to produce, a multiple of 2.5 ms
     * @param decodeFec     whether to decode the in-band FEC data instead of the packet
     * @param selfDelimited whether the packet uses self-delimited framing
     * @param packetOffset  receives the number of bytes the packet occupies at index 0, or
     *                      {@code null}
     * @param softClip      whether to soft-clip the output
     * @param dred          processed redundancy to conceal from, or {@code null}; requires deep PLC mode
     * @param dredOffset    the position of the concealed span before the packet that carried {@code dred}, in
     *                      samples
     * @return the number of samples per channel produced, or a negative error code
     */
    public int decodeNative(byte[] data, int dataOff, int len, float[] pcm, int pcmOff, int frameSize,
                            boolean decodeFec, boolean selfDelimited, int[] packetOffset, boolean softClip,
                            Dred dred, int dredOffset) {
        if ((decodeFec || len == 0 || data == null) && frameSize % (Fs / 400) != 0) {
            return OPUS_BAD_ARG;
        }
        if (dred != null && dred.isProcessed() && lpcnet != null) {
            dred.queueFeatures(lpcnet, dredOffset, frameSize, Fs);
        }
        if (len == 0 || data == null) {
            var pcm_count = 0;
            do {
                var ret = decodeFrame(null, 0, 0, pcm, pcmOff + pcm_count * channels, frameSize - pcm_count, false);
                if (ret < 0) {
                    return ret;
                }
                pcm_count += ret;
            } while (pcm_count < frameSize);
            last_packet_duration = pcm_count;
            return pcm_count;
        } else if (len < 0) {
            return OPUS_BAD_ARG;
        }
        var toc0 = data[dataOff] & 0xFF;
        var packet_mode = OpusPacket.getMode(toc0);
        var packet_bandwidth = OpusPacket.getBandwidth(toc0);
        var packet_frame_size = OpusPacket.getSamplesPerFrame(toc0, Fs);
        var packet_stream_channels = OpusPacket.getNbChannels(toc0);
        var layout = this.layout;
        var count = OpusPacket.parseImpl(data, dataOff, len, selfDelimited, layout);
        if (count < 0) {
            return count;
        }
        if (qext) {
            if (ignore_extensions) {
                iter.init(data, 0, 0, count);
            } else {
                iter.init(data, dataOff + layout.paddingOffset, layout.paddingLen, count);
            }
        }
        if (packetOffset != null) {
            packetOffset[0] = layout.packetOffset;
        }
        if (decodeFec) {
            if (frameSize < packet_frame_size || packet_mode == MODE_CELT_ONLY || this.mode == MODE_CELT_ONLY) {
                return decodeNative(null, 0, 0, pcm, pcmOff, frameSize, false, false, null, softClip);
            }
            var duration_copy = last_packet_duration;
            if (frameSize - packet_frame_size != 0) {
                var ret = decodeNative(null, 0, 0, pcm, pcmOff, frameSize - packet_frame_size, false, false, null, softClip);
                if (ret < 0) {
                    last_packet_duration = duration_copy;
                    return ret;
                }
            }
            this.mode = packet_mode;
            this.bandwidth = packet_bandwidth;
            this.frame_size = packet_frame_size;
            this.stream_channels = packet_stream_channels;
            var ret = decodeFrame(data, dataOff + layout.frames[0], layout.size[0],
                    pcm, pcmOff + channels * (frameSize - packet_frame_size), packet_frame_size, true);
            if (ret < 0) {
                return ret;
            }
            last_packet_duration = frameSize;
            return frameSize;
        }
        if (count * packet_frame_size > frameSize) {
            return OPUS_BUFFER_TOO_SMALL;
        }
        this.mode = packet_mode;
        this.bandwidth = packet_bandwidth;
        this.frame_size = packet_frame_size;
        this.stream_channels = packet_stream_channels;
        var nb_samples = 0;
        for (var i = 0; i < count; i++) {
            byte[] qextData = null;
            if (qext) {
                ext.frame = -1;
                ext.offset = 0;
                ext.length = 0;
                ext.id = -1;
                while (ext.frame < i) {
                    iterCopy.copyFrom(iter);
                    if (iter.find(ext, QEXT_EXTENSION_ID) <= 0) {
                        break;
                    }
                    if (ext.frame > i) {
                        iter.copyFrom(iterCopy);
                    }
                }
                if (ext.frame == i) {
                    qextData = data;
                }
            }
            var ret = decodeFrame(data, dataOff + layout.frames[i], layout.size[i], pcm,
                    pcmOff + nb_samples * channels, frameSize - nb_samples, false, qextData, ext.offset, ext.length);
            if (ret < 0) {
                return ret;
            }
            nb_samples += ret;
        }
        last_packet_duration = nb_samples;
        if (softClip) {
            OpusPacket.softClip(pcm, pcmOff, nb_samples, channels, softclip_mem);
        } else {
            softclip_mem[0] = 0;
            softclip_mem[1] = 0;
        }
        return nb_samples;
    }

    /**
     * Decodes one packet into 16-bit samples, or conceals when {@code len} is zero
     * ({@code opus_decode}).
     *
     * <p>For a packet decoded normally {@code frameSize} is the capacity of {@code pcm}: it is first
     * lowered to the packet's own duration, so a packet that fits decodes whole and a longer one
     * fails with {@link OpusDefines#OPUS_BUFFER_TOO_SMALL}. For a concealment or a forward error
     * correction decode it is the number of samples to produce, a multiple of 2.5 ms. The output is
     * soft-clipped and rounded to 16 bits.
     *
     * @param data      the buffer holding the packet, or {@code null} to conceal
     * @param dataOff   the index of the table-of-contents byte
     * @param len       the packet length, or {@code 0} to conceal
     * @param pcm       receives the interleaved samples
     * @param pcmOff    the index of the first output sample
     * @param frameSize the capacity of {@code pcm} in samples per channel, or the number of samples
     *                  to conceal or recover
     * @param decodeFec whether to decode the in-band FEC data instead of the packet
     * @return the number of samples per channel produced, or a negative error code
     */
    public int decode(byte[] data, int dataOff, int len, short[] pcm, int pcmOff, int frameSize, boolean decodeFec) {
        if (frameSize <= 0) {
            return OPUS_BAD_ARG;
        }
        if (data != null && len > 0 && !decodeFec) {
            var nb_samples = OpusPacket.getNbSamples(data, dataOff, len, Fs);
            if (nb_samples > 0) {
                frameSize = Math.min(frameSize, nb_samples);
            } else {
                return OPUS_INVALID_PACKET;
            }
        }
        var need = frameSize * channels;
        if (pcm_int16.length < need) {
            pcm_int16 = new float[need];
        }
        var out = pcm_int16;
        var ret = decodeNative(data, dataOff, len, out, 0, frameSize, decodeFec, false, null, true);
        if (ret > 0) {
            var count = ret * channels;
            for (var i = 0; i < count; i++) {
                pcm[pcmOff + i] = MathOps.float2int16(out[i]);
            }
        }
        return ret;
    }

    /**
     * Conceals {@code frameSize} samples from DRED features ({@code opus_decoder_dred_decode_float}).
     *
     * @param dred the processed redundancy of a later packet
     * @param dredOffset the position of the concealed span before that packet, in samples
     * @param pcm receives the interleaved samples
     * @param pcmOff the index of the first output sample
     * @param frameSize the number of samples per channel, a multiple of 2.5 ms
     * @return the number of samples per channel produced, or a negative error code
     */
    public int decodeDred(Dred dred, int dredOffset, float[] pcm, int pcmOff, int frameSize) {
        if (frameSize <= 0) {
            return OPUS_BAD_ARG;
        }
        return decodeNative(null, 0, 0, pcm, pcmOff, frameSize, false, false, null, false, dred, dredOffset);
    }

    /**
     * The float output of {@link #decode(byte[], int, int, short[], int, int, boolean)} before it
     * is rounded to 16 bits ({@code out} of {@code opus_decode}); sized for 120 ms and grown when a
     * longer concealment is requested.
     */
    private float[] pcm_int16;

    /**
     * The frame layout of the packet being decoded.
     */
    private final OpusPacket.Layout layout = new OpusPacket.Layout();
}
