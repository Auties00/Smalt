package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.subtitle.TtmlProfile;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Holds the settings of a {@link TsMuxer}. Instances are immutable and thread-safe; create them with
 * {@link #builder()} or a preset such as {@link #defaults()}.
 */
public final class TsMuxerOptions {
    /**
     * Enumerates the packet layouts.
     */
    public enum PacketFormat {
        /**
         * Plain 188-byte transport packets ({@code .ts}).
         */
        TS,

        /**
         * 192-byte packets: a four-byte {@code TP_extra_header} holding a 30-bit arrival time
         * stamp on the 27 MHz clock, then the transport packet ({@code .m2ts}, {@code .mts}).
         */
        M2TS
    }

    /**
     * Enumerates the framings of AAC.
     */
    public enum AacFraming {
        /**
         * ADTS ({@code stream_type 0x0F}): every access unit after an ADTS header.
         */
        ADTS,

        /**
         * LOAS/LATM ({@code stream_type 0x11}, ISO/IEC 14496-3 clause 1.7): every access unit in a LOAS
         * {@code AudioSyncStream} frame holding one {@code AudioMuxElement}, whose {@code StreamMuxConfig} the first
         * frame of every PES packet carries, as DVB broadcasts of HE-AAC use it.
         */
        LATM
    }

    /**
     * The options of {@link #defaults()}.
     */
    private static final TsMuxerOptions DEFAULTS = new TsMuxerOptions(PacketFormat.TS, 0, 100_000, 40_000, 700_000,
            1, 0x1000, 0x100, 6_000_000, null, null, Long.MIN_VALUE, AacFraming.ADTS, TtmlProfile.IMSC1_TEXT);

    /**
     * The options of {@link #m2ts()}.
     */
    private static final TsMuxerOptions M2TS = DEFAULTS.toBuilder().packetFormat(PacketFormat.M2TS).build();

    private final PacketFormat packetFormat;

    /**
     * The constant bit rate in bits per second, or {@code 0} for a variable rate.
     */
    private final long muxRate;

    private final long psiIntervalMicros;
    private final long pcrIntervalMicros;
    private final long delayMicros;
    private final int programNumber;
    private final int pmtPid;
    private final int firstPid;
    private final long segmentMicros;

    /**
     * The SAMPLE-AES key, or {@code null} for clear streams.
     */
    private final byte[] sampleAesKey;

    /**
     * The SAMPLE-AES initialization vector, or {@code null} for clear streams.
     */
    private final byte[] sampleAesIv;

    /**
     * The time that maps to the delay, in microseconds, or {@link Long#MIN_VALUE} for the first decoding time.
     */
    private final long timestampOrigin;

    private final AacFraming aacFraming;

    /**
     * The profile of the DVB TTML subtitles.
     */
    private final TtmlProfile ttmlProfile;

    private TsMuxerOptions(PacketFormat packetFormat, long muxRate, long psiIntervalMicros, long pcrIntervalMicros,
                           long delayMicros, int programNumber, int pmtPid, int firstPid, long segmentMicros,
                           byte[] sampleAesKey, byte[] sampleAesIv, long timestampOrigin, AacFraming aacFraming,
                           TtmlProfile ttmlProfile) {
        this.packetFormat = packetFormat;
        this.muxRate = muxRate;
        this.psiIntervalMicros = psiIntervalMicros;
        this.pcrIntervalMicros = pcrIntervalMicros;
        this.delayMicros = delayMicros;
        this.programNumber = programNumber;
        this.pmtPid = pmtPid;
        this.firstPid = firstPid;
        this.segmentMicros = segmentMicros;
        this.sampleAesKey = sampleAesKey;
        this.sampleAesIv = sampleAesIv;
        this.timestampOrigin = timestampOrigin;
        this.aacFraming = aacFraming;
        this.ttmlProfile = ttmlProfile;
    }

    /**
     * Returns the default options: 188-byte packets at a variable rate, with the program
     * association and map tables every 100 ms, a program clock reference at least every 40 ms, a
     * 700 ms multiplexing delay, program number 1 with its map table on PID {@code 0x1000} and
     * elementary streams from PID {@code 0x100}, as most transport stream writers do.
     *
     * @return the default options
     */
    public static TsMuxerOptions defaults() {
        return DEFAULTS;
    }

    /**
     * {@return the default options with the 192-byte packets of Blu-ray and AVCHD files}
     */
    public static TsMuxerOptions m2ts() {
        return M2TS;
    }

    /**
     * Returns a builder initialized with {@link #defaults()}.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder(DEFAULTS);
    }

    /**
     * {@return a builder initialized with these options}
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return the packet layout; {@link PacketFormat#TS} by default}
     */
    public PacketFormat packetFormat() {
        return packetFormat;
    }

    /**
     * {@return the constant bit rate the output is padded to with null packets, as broadcast
     * multiplexers need, in bits per second; at least 64000, or 0 for a variable rate; 0 by default}
     */
    public long muxRate() {
        return muxRate;
    }

    /**
     * {@return the interval between repetitions of the program association and map tables, in
     * microseconds; from 1 to 10000000; 100 ms by default}
     */
    public long psiIntervalMicros() {
        return psiIntervalMicros;
    }

    /**
     * {@return the longest interval between program clock references, in microseconds; from 1 to
     * 100000 (100 ms, ISO/IEC 13818-1 clause 2.7.2); 40 ms by default}
     */
    public long pcrIntervalMicros() {
        return pcrIntervalMicros;
    }

    /**
     * {@return the multiplexing delay, how far the program clock runs behind the decoding times, in
     * microseconds; from 0 to 10000000; 700 ms by default}
     *
     * <p>The timestamps are shifted so that the {@linkplain #timestampOriginMicros() timestamp origin} equals this
     * delay.
     */
    public long delayMicros() {
        return delayMicros;
    }

    /**
     * {@return the time of the input timeline that becomes the {@linkplain #delayMicros() delay} on the stream's 90
     * kHz timeline, in microseconds, or empty for the first decoding time written; empty by default}
     *
     * <p>Muxers given one origin write the same timestamps for the same input times, so that streams written apart
     * (the variants and alternate renditions of an HLS presentation) stay synchronized; timestamps before the origin
     * wrap modulo 2^33.
     */
    public OptionalLong timestampOriginMicros() {
        return timestampOrigin == Long.MIN_VALUE ? OptionalLong.empty() : OptionalLong.of(timestampOrigin);
    }

    /**
     * {@return the {@code program_number} of the program the tracks of
     * {@link TsMuxer#addTrack(com.github.auties00.smalt.track.Track)} join, the first program unless
     * {@link TsMuxer#addTrack(com.github.auties00.smalt.track.Track, int)} declares another first; from 1 to 65535; 1
     * by default}
     */
    public int programNumber() {
        return programNumber;
    }

    /**
     * {@return the PID of the map table of the first program, later programs taking the next PIDs; from {@code 0x10}
     * to {@code 0x1FFE}; {@code 0x1000} by default}
     */
    public int pmtPid() {
        return pmtPid;
    }

    /**
     * {@return the PID of the first elementary stream, later streams taking the next PIDs; from
     * {@code 0x10} to {@code 0x1F00}; {@code 0x100} by default}
     */
    public int firstPid() {
        return firstPid;
    }

    /**
     * {@return the shortest segment a segmented output cuts, in microseconds; positive; six seconds by
     * default}
     *
     * <p>A segment ends at the first key frame of the reference track once it lasts this long.
     */
    public long segmentMicros() {
        return segmentMicros;
    }

    /**
     * {@return the AES-128 key of the SAMPLE-AES encryption of the elementary streams, a copy, or empty for clear
     * streams; empty by default}
     *
     * <p>With a key, the muxer encrypts the samples as the HLS SAMPLE-AES format of the "MPEG-2 Stream Encryption
     * Format for HTTP Live Streaming" describes, with AES-128 in CBC mode and the initialization vector of
     * {@link #sampleAesInitializationVector()}, restarted for each NAL unit or audio frame:
     * <ul>
     *   <li>H.264: a slice (NAL unit types 1 and 5) longer than 48 bytes, as stored with its emulation prevention
     *       bytes, keeps its first 32 bytes clear, then the first of every ten 16-byte blocks is encrypted while more
     *       than 16 bytes are left, and the encrypted unit is escaped again, so that removing one level of emulation
     *       prevention bytes and decrypting gives the stored unit back; other NAL units stay clear;</li>
     *   <li>AAC: each ADTS frame keeps its header and the next 16 bytes clear and encrypts every whole block after
     *       them;</li>
     *   <li>AC-3 and E-AC-3: each syncframe keeps its first 16 bytes clear and encrypts every whole block after
     *       them, the chain running on through the syncframes of one E-AC-3 frame.</li>
     * </ul>
     * The encrypted streams take the {@code stream_type} values {@code 0xDB} (H.264), {@code 0xCF} (AAC),
     * {@code 0xC1} (AC-3) and {@code 0xC2} (E-AC-3) with a private data indicator descriptor ({@code zavc},
     * {@code aacd}, {@code ac3d}, {@code ec3d}), and the audio streams a registration descriptor {@code apad} carrying
     * their audio setup information. Tracks of other codecs raise {@link IllegalArgumentException} when they are
     * added.
     */
    public Optional<byte[]> sampleAesKey() {
        return Optional.ofNullable(sampleAesKey).map(byte[]::clone);
    }

    /**
     * {@return the 16-byte initialization vector of the SAMPLE-AES encryption, a copy, or empty for clear streams;
     * empty by default}
     */
    public Optional<byte[]> sampleAesInitializationVector() {
        return Optional.ofNullable(sampleAesIv).map(byte[]::clone);
    }

    /**
     * {@return the framing of AAC tracks; {@link AacFraming#ADTS} by default}
     *
     * <p>LATM carries every {@code AudioSpecificConfig}, those with an explicit signaling of HE-AAC included, which
     * ADTS cannot express; SAMPLE-AES encryption needs ADTS.
     */
    public AacFraming aacFraming() {
        return aacFraming;
    }

    /**
     * {@return the profile of the DVB TTML subtitles TTML tracks become; {@link TtmlProfile#IMSC1_TEXT} by default}
     *
     * <p>The TTML subtitling descriptor of each TTML track signals it as its {@code dvb_ttml_profile} (ETSI EN 303 560
     * Table 5: {@code 0x01} for the IMSC1 text profile, {@code 0x02} for EBU-TT-D), and the documents of the segments
     * a long packet is cut into are written in it. A packet short enough to be one segment keeps its document, which
     * must then conform to the profile: the IMSC1 text profile accepts EBU-TT-D documents as well as its own, EBU-TT-D
     * only its own. The value is {@link TtmlProfile#IMSC1_TEXT} or {@link TtmlProfile#EBU_TT_D}, the two DVB TTML
     * profiles Smalt writes.
     */
    public TtmlProfile ttmlProfile() {
        return ttmlProfile;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TsMuxerOptions that && packetFormat == that.packetFormat && muxRate == that.muxRate
                && psiIntervalMicros == that.psiIntervalMicros && pcrIntervalMicros == that.pcrIntervalMicros
                && delayMicros == that.delayMicros && programNumber == that.programNumber && pmtPid == that.pmtPid
                && firstPid == that.firstPid && segmentMicros == that.segmentMicros
                && Arrays.equals(sampleAesKey, that.sampleAesKey) && Arrays.equals(sampleAesIv, that.sampleAesIv)
                && timestampOrigin == that.timestampOrigin && aacFraming == that.aacFraming
                && ttmlProfile == that.ttmlProfile;
    }

    @Override
    public int hashCode() {
        return Objects.hash(packetFormat, muxRate, psiIntervalMicros, pcrIntervalMicros, delayMicros, programNumber, pmtPid,
                firstPid, segmentMicros, Arrays.hashCode(sampleAesKey), timestampOrigin, aacFraming, ttmlProfile);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The SAMPLE-AES key is not shown.
     */
    @Override
    public String toString() {
        return "TsMuxerOptions[packetFormat=" + packetFormat + ", muxRate=" + muxRate + ", psiIntervalMicros="
                + psiIntervalMicros + ", pcrIntervalMicros=" + pcrIntervalMicros + ", delayMicros=" + delayMicros
                + ", programNumber=" + programNumber + ", pmtPid=" + pmtPid + ", firstPid=" + firstPid
                + ", segmentMicros=" + segmentMicros + ", sampleAes=" + (sampleAesKey != null)
                + (timestampOrigin == Long.MIN_VALUE ? "" : ", timestampOriginMicros=" + timestampOrigin)
                + ", aacFraming=" + aacFraming + ", ttmlProfile=" + ttmlProfile + "]";
    }

    /**
     * Assembles {@link TsMuxerOptions} setting by setting.
     *
     * <p>Setters reject {@code null} and store numbers unchecked; {@link #build()} checks the ranges.
     * Instances are not thread-safe.
     */
    public static final class Builder {
        /**
         * The builder value of a variable rate; never a rate a caller can set.
         */
        private static final long VARIABLE_RATE = Long.MIN_VALUE;

        private PacketFormat packetFormat;
        private long muxRate;
        private long psiIntervalMicros;
        private long pcrIntervalMicros;
        private long delayMicros;
        private int programNumber;
        private int pmtPid;
        private int firstPid;
        private long segmentMicros;
        private byte[] sampleAesKey;
        private byte[] sampleAesIv;
        private long timestampOrigin;
        private AacFraming aacFraming;
        private TtmlProfile ttmlProfile;

        private Builder(TsMuxerOptions options) {
            this.packetFormat = options.packetFormat;
            this.muxRate = options.muxRate == 0 ? VARIABLE_RATE : options.muxRate;
            this.psiIntervalMicros = options.psiIntervalMicros;
            this.pcrIntervalMicros = options.pcrIntervalMicros;
            this.delayMicros = options.delayMicros;
            this.programNumber = options.programNumber;
            this.pmtPid = options.pmtPid;
            this.firstPid = options.firstPid;
            this.segmentMicros = options.segmentMicros;
            this.sampleAesKey = options.sampleAesKey;
            this.sampleAesIv = options.sampleAesIv;
            this.timestampOrigin = options.timestampOrigin;
            this.aacFraming = options.aacFraming;
            this.ttmlProfile = options.ttmlProfile;
        }

        /**
         * Sets the packet layout; see {@link TsMuxerOptions#packetFormat()}.
         *
         * @param format the value
         * @return this builder
         */
        public Builder packetFormat(PacketFormat format) {
            this.packetFormat = Objects.requireNonNull(format, "format");
            return this;
        }

        /**
         * Sets the constant bit rate; see {@link TsMuxerOptions#muxRate()}.
         *
         * @param bitsPerSecond the value, at least 64000
         * @return this builder
         */
        public Builder muxRate(long bitsPerSecond) {
            this.muxRate = bitsPerSecond;
            return this;
        }

        /**
         * Writes the stream at a variable rate; see {@link TsMuxerOptions#muxRate()}.
         *
         * @return this builder
         */
        public Builder noMuxRate() {
            this.muxRate = VARIABLE_RATE;
            return this;
        }

        /**
         * Sets the program table interval; see {@link TsMuxerOptions#psiIntervalMicros()}.
         *
         * @param micros the value
         * @return this builder
         */
        public Builder psiIntervalMicros(long micros) {
            this.psiIntervalMicros = micros;
            return this;
        }

        /**
         * Sets the longest clock reference interval; see {@link TsMuxerOptions#pcrIntervalMicros()}.
         *
         * @param micros the value
         * @return this builder
         */
        public Builder pcrIntervalMicros(long micros) {
            this.pcrIntervalMicros = micros;
            return this;
        }

        /**
         * Sets the multiplexing delay; see {@link TsMuxerOptions#delayMicros()}.
         *
         * @param micros the value
         * @return this builder
         */
        public Builder delayMicros(long micros) {
            this.delayMicros = micros;
            return this;
        }

        /**
         * Sets the timestamp origin; see {@link TsMuxerOptions#timestampOriginMicros()}.
         *
         * @param micros the value, greater than {@link Long#MIN_VALUE}
         * @return this builder
         * @throws IllegalArgumentException if {@code micros} is {@link Long#MIN_VALUE}
         */
        public Builder timestampOriginMicros(long micros) {
            if (micros == Long.MIN_VALUE) {
                throw new IllegalArgumentException("timestamp origin " + micros);
            }
            this.timestampOrigin = micros;
            return this;
        }

        /**
         * Takes the first decoding time written as the timestamp origin, the default; see
         * {@link TsMuxerOptions#timestampOriginMicros()}.
         *
         * @return this builder
         */
        public Builder automaticTimestampOrigin() {
            this.timestampOrigin = Long.MIN_VALUE;
            return this;
        }

        /**
         * Sets the program number; see {@link TsMuxerOptions#programNumber()}.
         *
         * @param number the value
         * @return this builder
         */
        public Builder programNumber(int number) {
            this.programNumber = number;
            return this;
        }

        /**
         * Sets the PID of the program map table; see {@link TsMuxerOptions#pmtPid()}.
         *
         * @param pid the value
         * @return this builder
         */
        public Builder pmtPid(int pid) {
            this.pmtPid = pid;
            return this;
        }

        /**
         * Sets the PID of the first elementary stream; see {@link TsMuxerOptions#firstPid()}.
         *
         * @param pid the value
         * @return this builder
         */
        public Builder firstPid(int pid) {
            this.firstPid = pid;
            return this;
        }

        /**
         * Sets the shortest segment; see {@link TsMuxerOptions#segmentMicros()}.
         *
         * @param micros the value
         * @return this builder
         */
        public Builder segmentMicros(long micros) {
            this.segmentMicros = micros;
            return this;
        }

        /**
         * Sets the framing of AAC tracks; see {@link TsMuxerOptions#aacFraming()}.
         *
         * @param framing the value
         * @return this builder
         */
        public Builder aacFraming(AacFraming framing) {
            this.aacFraming = Objects.requireNonNull(framing, "framing");
            return this;
        }

        /**
         * Sets the profile of the DVB TTML subtitles; see {@link TsMuxerOptions#ttmlProfile()}.
         *
         * @param profile the value, {@link TtmlProfile#IMSC1_TEXT} or {@link TtmlProfile#EBU_TT_D}
         * @return this builder
         * @throws IllegalArgumentException if the profile is not a DVB TTML profile
         */
        public Builder ttmlProfile(TtmlProfile profile) {
            Objects.requireNonNull(profile, "profile");
            if (profile != TtmlProfile.IMSC1_TEXT && profile != TtmlProfile.EBU_TT_D) {
                throw new IllegalArgumentException("DVB TTML subtitles are IMSC1 text or EBU-TT-D, not " + profile);
            }
            this.ttmlProfile = profile;
            return this;
        }

        /**
         * Sets the SAMPLE-AES encryption of the elementary streams; see {@link TsMuxerOptions#sampleAesKey()}.
         *
         * @param key the 16-byte AES key, copied
         * @param initializationVector the 16-byte initialization vector, copied
         * @return this builder
         */
        public Builder sampleAes(byte[] key, byte[] initializationVector) {
            this.sampleAesKey = key.clone();
            this.sampleAesIv = initializationVector.clone();
            return this;
        }

        /**
         * Writes clear elementary streams, the default; see {@link TsMuxerOptions#sampleAesKey()}.
         *
         * @return this builder
         */
        public Builder noSampleAes() {
            this.sampleAesKey = null;
            this.sampleAesIv = null;
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         * @throws IllegalArgumentException if a value is outside the range its accessor documents, or the SAMPLE-AES
         * key or initialization vector is not 16 bytes long
         */
        public TsMuxerOptions build() {
            if (sampleAesKey != null && (sampleAesKey.length != 16 || sampleAesIv.length != 16)) {
                throw new IllegalArgumentException("the SAMPLE-AES key and initialization vector must be 16 bytes");
            }
            var rate = muxRate == VARIABLE_RATE ? 0 : Checks.inRange("mux rate", muxRate, 64_000, Long.MAX_VALUE);
            return new TsMuxerOptions(packetFormat, rate,
                    Checks.inRange("program table interval", psiIntervalMicros, 1, 10_000_000L),
                    Checks.inRange("clock reference interval", pcrIntervalMicros, 1, 100_000L),
                    Checks.inRange("multiplexing delay", delayMicros, 0, 10_000_000L),
                    Checks.inRange("program number", programNumber, 1, 0xFFFF),
                    Checks.inRange("program map PID", pmtPid, 0x10, 0x1FFE),
                    Checks.inRange("first elementary PID", firstPid, 0x10, 0x1F00),
                    Checks.positive("segment duration", segmentMicros), sampleAesKey, sampleAesIv, timestampOrigin,
                    aacFraming, ttmlProfile);
        }
    }
}
