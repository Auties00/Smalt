package com.github.auties00.smalt.container.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.internal.subtitle.SubRipText;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import java.io.IOException;

/**
 * Demuxes a SubRip ({@code .srt}) file into one {@link Codec#SUBRIP} track.
 *
 * <p>The file is read whole, from a source of known or unknown size, and decoded as UTF-8, UTF-16 or
 * UTF-32 when it starts with a byte order mark, and otherwise in the encoding of
 * {@link DemuxerOptions#charset()} or the one detected; line breaks may be {@code CRLF}, {@code LF} or
 * {@code CR}. Cues are found by their timing lines, so wrong or missing counters,
 * missing blank lines between cues and blank lines inside a cue are tolerated, and they are
 * returned in start order whatever their order in the file. Each packet is one cue, its text with
 * the SubRip markup kept, in a millisecond time base.
 *
 * <p>Instances are not thread-safe. The source is not closed by the demuxer.
 */
public final class SubRipDemuxer extends CueFileDemuxer {
    /**
     * Opens a SubRip file under the default limits.
     *
     * @param source the input
     * @throws IOException if reading the source fails
     * @throws MediaException.LimitExceeded if the file is larger than the limits allow
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public SubRipDemuxer(MediaSource source) throws IOException, MediaException, InterruptedException {
        this(source, DemuxerOptions.defaults());
    }

    /**
     * Constructs a demuxer over {@code source} that enforces the limits of {@code options}.
     *
     * @param source the input, not closed by this demuxer
     * @param options the limits and the text encoding
     * @throws IOException if reading the source fails
     * @throws MediaException.LimitExceeded if the file is larger than the limits allow
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public SubRipDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        super(Codec.SUBRIP, null, SubRipText.parse(readText(source, options)));
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.SUBRIP;
    }
}
