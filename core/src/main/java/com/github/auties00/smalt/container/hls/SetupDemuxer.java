package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Attachment;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.ChapterEdition;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.container.internal.AacExtensions;
import com.github.auties00.smalt.container.internal.ExactSeeks;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.header.AacRates;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Presents the audio track of encrypted packed audio as its audio setup information describes it: the priming is the
 * track's {@link AudioTrack#skipSamples() skipped samples}, and an HE-AAC {@code AudioSpecificConfig} (audio type
 * {@code zach} or {@code zacp}, object type 5 or 29) over the core the ADTS headers describe is the track's
 * configuration, which gives its output rate. Everything else is the wrapped demuxer's.
 */
final class SetupDemuxer implements Demuxer {
    static {
        // the wrapped demuxer seeks
        ExactSeeks.register(SetupDemuxer.class, demuxer -> ExactSeeks.exact(((SetupDemuxer) demuxer).demuxer));
    }

    /**
     * The demuxer of the frames.
     */
    private final Demuxer demuxer;

    /**
     * Its tracks, the audio one described by the setup information.
     */
    private final List<Track> tracks;

    /**
     * Runs the calls that read, whose state is the wrapped demuxer's.
     */
    private final ReaderCalls<ReaderState.None> calls = new ReaderCalls<>(ReaderState.None::new);

    private SetupDemuxer(Demuxer demuxer, List<Track> tracks) {
        this.demuxer = demuxer;
        this.tracks = tracks;
    }

    /**
     * Returns a demuxer whose audio track the audio setup information of encrypted packed audio describes.
     *
     * @param demuxer the demuxer of the frames, closed by the returned one
     * @param setup the setup information of the first segment, or {@code null}
     * @return the demuxer, {@code demuxer} itself when the setup information changes nothing
     */
    static Demuxer of(Demuxer demuxer, PackedAudioSource.Setup setup) throws InterruptedException {
        if (setup == null) {
            return demuxer;
        }
        var tracks = new ArrayList<Track>();
        var changed = false;
        for (var track : demuxer.tracks()) {
            var described = track instanceof AudioTrack audio ? describe(audio, setup) : track;
            changed |= described != track;
            tracks.add(described);
        }
        return changed ? new SetupDemuxer(demuxer, List.copyOf(tracks)) : demuxer;
    }

    /**
     * Describes an audio track by the setup information.
     *
     * @param track the track its frames describe
     * @param setup the setup information
     * @return the track, or {@code track} itself when the setup information changes nothing
     */
    static AudioTrack describe(AudioTrack track, PackedAudioSource.Setup setup) throws InterruptedException {
        var core = track.codec() == Codec.AAC ? coreRate(track.codecConfig().orElse(null)) : 0;
        if (core <= 0) {
            core = track.sampleRate();
        }
        // the priming counts samples of the core rate, which an output rate HE-AAC doubles
        var skip = core > 0 && track.sampleRate() > 0 ? (long) setup.priming() * track.sampleRate() / core
                : setup.priming();
        var builder = track.toBuilder().skipSamples(skip);
        var config = heAacConfig(track, setup);
        if (config != null) {
            builder.codecConfig(config);
        }
        var described = builder.build();
        if (config != null && described.sampleRate() == core) {
            described = AacExtensions.refine(described, null);
        }
        return described.equals(track) ? track : described;
    }

    /**
     * Returns the {@code AudioSpecificConfig} of the setup information when it declares HE-AAC over the core of the
     * track's configuration.
     *
     * @param track the AAC track the ADTS headers describe
     * @param setup the setup information
     * @return the configuration, or {@code null}
     */
    private static byte[] heAacConfig(AudioTrack track, PackedAudioSource.Setup setup) {
        var config = setup.data();
        var own = track.codecConfig().orElse(null);
        if (track.codec() != Codec.AAC || own == null || own.length < 2 || config.length < 2
                || !setup.audioType().equals("zach") && !setup.audioType().equals("zacp")) {
            return null;
        }
        var objectType = (config[0] & 0xFF) >>> 3;
        return (objectType == 5 || objectType == 29) && frequencyIndex(config) == frequencyIndex(own)
                && channelConfiguration(config) == channelConfiguration(own) ? config.clone() : null;
    }

    private static int frequencyIndex(byte[] config) {
        return (config[0] & 0x07) << 1 | (config[1] & 0xFF) >>> 7;
    }

    private static int channelConfiguration(byte[] config) {
        return (config[1] >>> 3) & 0x0F;
    }

    /**
     * {@return the core rate of an {@code AudioSpecificConfig} with a five-bit object type and a sampling frequency
     * index, or 0 for another one}
     *
     * @param config the configuration, or {@code null}
     */
    private static int coreRate(byte[] config) {
        if (config == null || config.length < 2 || (config[0] & 0xFF) >>> 3 == 31) {
            return 0;
        }
        return AacRates.rate(frequencyIndex(config));
    }

    @Override
    public ContainerFormat format() {
        return demuxer.format();
    }

    @Override
    public String formatName() {
        return demuxer.formatName();
    }

    @Override
    public List<Track> tracks() {
        return tracks;
    }

    @Override
    public Map<String, String> metadata() {
        return demuxer.metadata();
    }

    @Override
    public Map<String, String> trackMetadata(int trackId) {
        return demuxer.trackMetadata(trackId);
    }

    @Override
    public Set<TrackDisposition> trackDisposition(int trackId) {
        return demuxer.trackDisposition(trackId);
    }

    @Override
    public List<Chapter> chapters() throws IOException, InterruptedException {
        return demuxer.chapters();
    }

    @Override
    public List<ChapterEdition> chapterEditions() throws IOException, InterruptedException {
        return demuxer.chapterEditions();
    }

    @Override
    public List<Attachment> attachments() {
        return demuxer.attachments();
    }

    @Override
    public Optional<Timecode> timecode() {
        return demuxer.timecode();
    }

    @Override
    public List<AttachedPicture> attachedPictures() {
        return demuxer.attachedPictures();
    }

    @Override
    public long durationMicros() throws IOException, MediaException, InterruptedException {
        return demuxer.durationMicros();
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(demuxer::read);
    }

    @Override
    public boolean isSeekable() {
        return demuxer.isSeekable();
    }

    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> demuxer.seek(micros));
    }

    @Override
    public void close() {
        demuxer.close();
    }
}
