package com.github.auties00.smalt.container.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.internal.subtitle.TextFiles;
import com.github.auties00.smalt.internal.subtitle.WebVttText;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Demuxes a WebVTT ({@code .vtt}) file into one {@link Codec#WEBVTT} track.
 *
 * <p>The file is read whole and decoded like a SubRip file (a byte order mark, then the encoding of
 * {@link DemuxerOptions#charset()} or the one detected), must start with the {@code WEBVTT}
 * signature and is parsed with the WebVTT parser algorithm of the W3C specification. The track configuration is the
 * file header: the {@code WEBVTT} block and the {@code STYLE}, {@code REGION} and {@code NOTE}
 * blocks before the first cue. Each packet is one cue payload, with the cue identifier and
 * settings as side data, in a millisecond time base; cues are returned in start order.
 *
 * <p>Instances are not thread-safe. The source is not closed by the demuxer.
 */
public final class WebVttDemuxer extends CueFileDemuxer {
    /**
     * Opens a WebVTT file under the default limits.
     *
     * @param source the input
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file does not start with the WebVTT signature
     * @throws MediaException.LimitExceeded if the file is larger than the limits allow
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public WebVttDemuxer(MediaSource source) throws IOException, MediaException, InterruptedException {
        this(source, DemuxerOptions.defaults());
    }

    /**
     * Constructs a demuxer over {@code source} that enforces the limits of {@code options}.
     *
     * @param source the input, not closed by this demuxer
     * @param options the limits and the text encoding
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file does not start with the WebVTT signature
     * @throws MediaException.LimitExceeded if the file is larger than the limits allow
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public WebVttDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        this(WebVttText.parse(TextFiles.decodeVerbatim(readBytes(source, options), options.charset().orElse(null))));
    }

    /**
     * Constructs a demuxer from a parsed document.
     *
     * @param document the parsed file
     */
    private WebVttDemuxer(WebVttText.Document document) {
        super(Codec.WEBVTT, document.header().getBytes(StandardCharsets.UTF_8), document.cues());
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.WEBVTT;
    }
}
