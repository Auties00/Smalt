package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Packages the packets an application writes into an HLS or DASH presentation, as they come: the writer that
 * {@link Packager#open(List, PackageOutput, PackagingOptions)} returns.
 *
 * <p>Each rendition's packets are written in decoding order, each naming its track by the identifier the
 * rendition declares; across renditions, packets are written roughly in time order, as a live source produces
 * them, and a subtitle cue before the audio and video it overlaps. Segments are written as they complete, and an
 * event or live presentation rewrites its playlists and manifest after each; {@link #finish()} ends the
 * presentation. Instances are not thread-safe.
 *
 * <p>Interrupts: a call that ends with {@link InterruptedException} had no effect and may be made again, or another
 * one in its place. A {@link #writePacket(String, Packet)} interrupted while it waits for a file of its own does not
 * throw: what it still has to write to the files is owed, it returns with the interrupt status set, and the next call
 * writes it first, so the files are those of a run that was never interrupted. {@link #finish()} gathers what it
 * writes and commits it at its end: interrupted before it replaced or deleted a file that was there before (a playlist
 * or manifest an event or live presentation already wrote, a segment past a live window), it takes back the files it
 * created and cuts back the files it appended to, throws, and had no effect, so a {@code finish()} or a
 * {@code writePacket} may follow; once it replaced such a file it completes whatever interrupts the thread, and returns
 * with the interrupt status set. A file the presentation did not write before is taken as absent: one of the same name
 * left in the output by another run is deleted, not restored, when a finish that replaced it is taken back.
 */
public final class PackageWriter implements AutoCloseable {
    /**
     * The presentation being written.
     */
    private final Presentation presentation;

    /**
     * The index of each rendition, by name.
     */
    private final Map<String, Integer> renditions = new HashMap<>();

    /**
     * The result, once finished.
     */
    private PackagingResult result;

    /**
     * Whether the writer was closed.
     */
    private boolean closed;

    /**
     * Constructs a writer.
     *
     * @param presentation the presentation the packets are written to
     * @param names the rendition names, in order
     */
    PackageWriter(Presentation presentation, List<String> names) {
        this.presentation = presentation;
        for (var index = 0; index < names.size(); index++) {
            renditions.put(names.get(index), index);
        }
    }

    /**
     * Writes one packet of a rendition.
     *
     * <p>A packet of a track the rendition does not package (a variant's second audio track, the audio of a
     * variant next to audio renditions) is ignored.
     *
     * @param rendition the name of the rendition, as {@link Packager#open(List, PackageOutput, PackagingOptions)}
     * named it ({@code r0}, {@code r1} and so on for unnamed ones)
     * @param packet the packet, carrying the identifier of one of the rendition's tracks
     * @throws IllegalArgumentException if no rendition has that name
     * @throws IOException if writing a segment or a manifest fails
     * @throws MediaException.Malformed if the packet cannot be packaged, for example a timestamp going backwards
     * @throws MediaException.Unsupported if the packet changes its track's codec configuration and the segment
     * format cannot store the change, or a segment of HLS playlists reaches the target duration plus half a second
     * without a key frame to end it ({@link PackagingOptions#targetDuration()}); the writer then cannot go on
     * @throws MediaException.LimitExceeded if the packet is a TTML document of a subtitle rendition, which is
     * converted to WebVTT segments, above the default limits
     * @throws MediaException.CapacityExceeded if a segment would exceed what the segment format can represent
     * @throws InterruptedException if the thread is interrupted before the call or while it writes what an earlier call
     * owes; the call had no effect
     * @throws IllegalStateException if the writer is closed or finished
     */
    public void writePacket(String rendition, Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(rendition, "rendition");
        Objects.requireNonNull(packet, "packet");
        checkOpen();
        var index = renditions.get(rendition);
        if (index == null) {
            throw new IllegalArgumentException("no rendition is named " + rendition);
        }
        presentation.write(index, packet);
    }

    /**
     * Adds a timed event to the presentation, delivered as {@link PackagingOptions#eventDelivery()} chooses: listed
     * by the DASH manifest and the HLS media playlists (as an {@code EXT-X-DATERANGE}) from their next version on, or
     * carried by the first CMAF segment written from now on whose media reaches the event's presentation time (the
     * next one, for an event whose time has passed), or before the first packet of a transport stream segment whose
     * decoding time reaches it (see {@link PackagingOptions.EventDelivery#IN_BAND}).
     *
     * @param event the event, its presentation time on the media timeline of the renditions
     * @throws IllegalArgumentException if the event is delivered in a DASH manifest and its message data is not text
     * the manifest can hold (see {@link PackagingOptions#events()}), in an HLS date range whose attributes cannot
     * hold its scheme or value, or in transport stream segments that do not carry its scheme
     * @throws IllegalStateException if the writer is finished or closed, or neither delivery applies: no DASH
     * manifest and no HLS program date and time for {@link PackagingOptions.EventDelivery#MANIFEST}, segments
     * other than CMAF and MPEG-TS for {@link PackagingOptions.EventDelivery#IN_BAND}
     */
    public void writeEvent(EventMessage event) {
        Objects.requireNonNull(event, "event");
        checkOpen();
        presentation.addEvent(event);
    }

    /**
     * Ends the presentation: writes the last segments and the complete playlists and manifest.
     *
     * @return the description of what was written
     * @throws IllegalStateException if the writer is finished or closed
     * @throws IOException if writing fails
     * @throws MediaException.Malformed if what was written cannot be packaged
     * @throws MediaException.Unsupported if a playlist cannot describe what was written, such as a segment longer
     * than the target duration of an HLS playlist
     * @throws MediaException.LimitExceeded if data the segment muxers parse exceeds the default limits
     * @throws MediaException.CapacityExceeded if a segment would exceed what the segment format can represent
     * @throws InterruptedException if the thread is interrupted before the call, while it writes what an earlier call
     * owes, or while it writes its own files before it replaced or deleted a file that was there before: the call had
     * no effect (see the class description)
     */
    public PackagingResult finish()
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        checkOpen();
        result = presentation.finish();
        return result;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Closing a writer that was not finished releases its muxers and files without writing the last segments
     * or completing the manifests. Closing twice has no effect.
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        presentation.close();
    }

    /**
     * Rejects a call to a finished or closed writer.
     *
     * @throws IllegalStateException if the writer is finished or closed
     */
    private void checkOpen() {
        if (closed || result != null) {
            throw new IllegalStateException("the presentation writer is " + (closed ? "closed" : "finished"));
        }
    }
}
