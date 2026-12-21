package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.audio.AudioDecoderOptions;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.internal.bits.MsbBitReader;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;

import java.util.Objects;

/**
 * Finds the output format of AAC tracks whose container declares the rate of the AAC core
 * instead of the rate spectral band replication (HE-AAC) decodes to.
 *
 * <p>Containers describe an HE-AAC track inconsistently: an MP4 sample entry or a Matroska
 * {@code SamplingFrequency} often carries the core rate, the {@code AudioSpecificConfig} may
 * signal the extensions explicitly or leave them to the raw data blocks (implicit signaling),
 * and a mono core may decode to stereo through parametric stereo. A demuxer passes such a track
 * and its first packet to {@link #refine(AudioTrack, byte[])}, which decodes the packet with the
 * registered AAC decoder, as players do, and declares the rate and layout the decoder outputs; without a decoder,
 * a configuration that signals the extensions explicitly gives the output rate itself, and parametric stereo a
 * mono core's stereo output, while an implicit signaling stays unknown and the container's rate is kept.
 * Only tracks that can carry the extensions are decoded: those whose configuration signals them
 * explicitly (object types 5 and 29, or the backward-compatible sync extension after a Low Complexity
 * configuration, whatever rate the container declares), and Low Complexity tracks at a core rate of at most
 * 24 kHz, where implicit HE-AAC is found. The time base, and with it every timestamp, stays as the
 * container declares it.
 */
public final class AacExtensions {
    /**
     * The highest core rate at which an implicitly signaled extension is looked for; above it,
     * HE-AAC would output more than 48 kHz and is not found in practice.
     */
    public static final int MAX_IMPLICIT_CORE_RATE = 24000;

    /**
     * The object type of AAC Low Complexity.
     */
    private static final int AOT_LC = 2;

    /**
     * The object type of spectral band replication.
     */
    private static final int AOT_SBR = 5;

    /**
     * The object type of parametric stereo.
     */
    private static final int AOT_PS = 29;

    /**
     * The sampling rates of the sampling frequency indices of ISO/IEC 14496-3.
     */
    private static final int[] SAMPLE_RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000,
            11025, 8000, 7350};

    /**
     * The format the AAC decoder outputs.
     *
     * @param sampleRate the output rate
     * @param layout the output layout, or {@code null} when the configuration alone gave the format and keeps the
     * declared one
     */
    public record Format(int sampleRate, ChannelLayout layout) {
    }
    private AacExtensions() {
        throw new AssertionError();
    }

    /**
     * Returns whether a track may decode to another rate or layout than it declares.
     *
     * <p>That is an AAC track with an {@code AudioSpecificConfig} that signals spectral band
     * replication backward-compatibly, or one that declares no rate or the core rate and signals it
     * explicitly or is Low Complexity at a core rate of at most {@link #MAX_IMPLICIT_CORE_RATE}.
     *
     * @param track a track as the container declares it
     * @return {@code true} when {@link #refine(AudioTrack, byte[])} should look at its first packet
     */
    public static boolean mayRefine(AudioTrack track) {
        if (track.codec() != Codec.AAC || track.codecConfig().isEmpty()) {
            return false;
        }
        var config = track.codecConfig().get();
        if (config.length < 2) {
            return false;
        }
        var reader = new MsbBitReader(config);
        var objectType = reader.read(5);
        if (objectType == 31) {
            objectType = 32 + reader.read(6);
        }
        var index = reader.read(4);
        var coreRate = index == 15 ? reader.read(24) : index < SAMPLE_RATES.length ? SAMPLE_RATES[index] : 0;
        if (coreRate <= 0) {
            return false;
        }
        if (objectType == AOT_LC && signalsBackwardCompatible(reader)) {
            return true;
        }
        var declared = track.sampleRate();
        if (declared != 0 && declared != coreRate) {
            return false;
        }
        return objectType == AOT_SBR || objectType == AOT_PS
                || (objectType == AOT_LC && coreRate <= MAX_IMPLICIT_CORE_RATE);
    }

    /**
     * Returns whether a Low Complexity {@code AudioSpecificConfig} ends with the backward-compatible signaling of
     * spectral band replication (the sync extension {@code 0x2B7} of ISO/IEC 14496-3 clause 1.6.5 with the object
     * type of SBR and {@code sbrPresentFlag} set), after which the
     * parametric stereo sync extension {@code 0x548} may follow: the container then usually declares the output
     * rate, and a mono core may decode to stereo.
     *
     * @param reader the reader, after the sampling frequency index
     * @return {@code true} for a backward-compatible signaling of present SBR
     */
    private static boolean signalsBackwardCompatible(MsbBitReader reader) {
        var channels = reader.read(4);
        if (channels == 0) {
            // a program config element, whose length is not needed here: no backward-compatible signaling is read
            return false;
        }
        reader.read(1);
        if (reader.read(1) == 1) {
            reader.read(14);
        }
        reader.read(1);
        // ffmpeg's encoder writes the extension with sbrPresentFlag 0 to signal plain Low Complexity
        return reader.bitsLeft() >= 17 && reader.read(11) == 0x2B7 && reader.read(5) == AOT_SBR
                && reader.read(1) == 1;
    }

    /**
     * Decodes a packet of a track and returns the format of the first buffer the decoder outputs.
     *
     * <p>The packet is decoded with a copy of the track that declares no rate, so that the
     * decoder decides the output rate from the configuration and the packet alone.
     *
     * @param track the AAC track
     * @param packet the payload of its first packet
     * @return the format, or {@code null} when no AAC decoder is registered or the packet decodes to
     * no buffer
     */
    public static Format decodeFormat(AudioTrack track, byte[] packet) throws InterruptedException {
        if (!AudioDecoders.isSupported(Codec.AAC)) {
            return null;
        }
        var probe = track.toBuilder().sampleRate(0).skipSamples(0).build();
        try (var decoder = AudioDecoders.create(probe, AudioDecoderOptions.defaults())) {
            decoder.decode(new Packet(probe.id(), packet, 0, 0, Packet.UNKNOWN_DURATION, true));
            var buffer = decoder.poll();
            return buffer == null ? null : new Format(buffer.sampleRate(), buffer.layout());
        } catch (MediaException exception) {
            return null;
        }
    }

    /**
     * Returns a track that declares the format its first packet decodes to.
     *
     * <p>When {@link #mayRefine(AudioTrack)} holds and the packet decodes to another rate or
     * layout than the track declares (or, when it cannot be decoded, the configuration signals them explicitly), the
     * returned copy declares the decoded ones, with {@link AudioTrack#skipSamples()} rescaled from the declared rate
     * to the decoded one; otherwise {@code track} itself is returned.
     *
     * @param track a track as the container declares it
     * @param packet the payload of its first packet, or {@code null} when it cannot be read
     * @return the refined track, or {@code track}
     */
    public static AudioTrack refine(AudioTrack track, byte[] packet) throws InterruptedException {
        if (!mayRefine(track)) {
            return track;
        }
        var format = packet == null ? null : decodeFormat(track, packet);
        if (format == null || format.sampleRate() <= 0) {
            format = explicitFormat(track);
            if (format == null) {
                return track;
            }
        }
        var declared = track.sampleRate();
        var layout = track.layout().orElse(null);
        if (format.sampleRate() == declared && Objects.equals(format.layout(), layout)) {
            return track;
        }
        var skip = declared > 0 ? track.skipSamples() * format.sampleRate() / declared : track.skipSamples();
        var builder = track.toBuilder()
                .sampleRate(format.sampleRate())
                .skipSamples(skip);
        if (format.layout() != null) {
            builder.layout(format.layout());
        }
        return builder.build();
    }

    /**
     * Returns the output format an {@code AudioSpecificConfig} signals explicitly: the
     * {@code extensionSamplingFrequency} of object types 5 and 29, or of the backward-compatible sync extension
     * {@code 0x2B7} with {@code sbrPresentFlag} set, and stereo for a mono core with parametric stereo (object type
     * 29, or the sync extension {@code 0x548} with {@code psPresentFlag} set).
     *
     * @param track the AAC track
     * @return the format, its layout {@code null} when the track's own stays, or {@code null} when the
     * configuration signals no extension explicitly
     */
    private static Format explicitFormat(AudioTrack track) {
        var reader = new MsbBitReader(track.codecConfig().orElseThrow());
        var objectType = reader.read(5);
        if (objectType == 31) {
            objectType = 32 + reader.read(6);
        }
        if (reader.read(4) == 15) {
            reader.read(24);
        }
        var channels = reader.read(4);
        boolean stereo;
        if (objectType == AOT_SBR || objectType == AOT_PS) {
            stereo = objectType == AOT_PS;
        } else if (objectType == AOT_LC && channels != 0) {
            reader.read(1);
            if (reader.read(1) == 1) {
                reader.read(14);
            }
            reader.read(1);
            if (reader.bitsLeft() < 17 || reader.read(11) != 0x2B7 || reader.read(5) != AOT_SBR
                    || reader.read(1) != 1) {
                return null;
            }
            stereo = false;
        } else {
            return null;
        }
        var index = reader.read(4);
        var rate = index == 15 ? reader.read(24) : index < SAMPLE_RATES.length ? SAMPLE_RATES[index] : 0;
        if (objectType == AOT_LC && reader.bitsLeft() >= 12 && reader.read(11) == 0x548) {
            stereo = reader.read(1) == 1;
        }
        if (reader.bitsLeft() < 0 || rate <= 0) {
            return null;
        }
        return new Format(rate, stereo && channels == 1 ? ChannelLayout.STEREO : null);
    }
}
