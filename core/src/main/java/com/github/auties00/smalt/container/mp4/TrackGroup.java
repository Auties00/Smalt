package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.heif.BoxCursor;
import com.github.auties00.smalt.internal.io.FourCc;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Describes a group of tracks a track belongs to, as one track group type box of its track group box
 * ({@code trgr}, ISO/IEC 14496-12 clause 8.3.4) declares it: the tracks whose boxes of the same type carry the same
 * identifier form the group, for example the alternative sources of one scene ({@code msrc}), the views of a
 * stereoscopic pair ({@code ster}) or the sub-picture tracks of a VVC picture ({@code alte} and its kin).
 * {@link Mp4Demuxer#trackGroups(int)} reads them, and {@link Mp4Muxer#setTrackGroups(int, List)} and
 * {@link FragmentedMp4Muxer#setTrackGroups(int, List)} write them.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param type the four-character track grouping type, such as {@code "msrc"}
 * @param id the {@code track_group_id} shared by the tracks of the group; an unsigned 32-bit value
 * @param data the fields that follow the identifier in a box of a type that defines more, or an empty array; shared,
 * not copied
 */
public record TrackGroup(String type, long id, byte[] data) {
    /**
     * Validates the group.
     *
     * @throws NullPointerException if the type or the data is {@code null}
     * @throws IllegalArgumentException if the type is not four characters of ISO 8859-1 or the identifier does not
     * fit an unsigned 32-bit field
     */
    public TrackGroup {
        FourCc.of(Objects.requireNonNull(type, "type"));
        if (type.chars().anyMatch(character -> character > 0xFF)) {
            throw new IllegalArgumentException("not a four-character code: " + type);
        }
        Objects.requireNonNull(data, "data");
        if (id < 0 || id > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("invalid track group id " + id);
        }
    }

    /**
     * Returns a group of a type that defines no field after the identifier.
     *
     * @param type the four-character track grouping type
     * @param id the identifier shared by the tracks of the group
     * @return the group
     */
    public static TrackGroup of(String type, long id) {
        return new TrackGroup(type, id, new byte[0]);
    }

    /**
     * Compares two groups field by field, the data by content.
     *
     * @param other the object to compare with
     * @return whether {@code other} is an equal group
     */
    @Override
    public boolean equals(Object other) {
        return other == this || other instanceof TrackGroup that && type.equals(that.type) && id == that.id
                && java.util.Arrays.equals(data, that.data);
    }

    /**
     * Returns a hash code consistent with {@link #equals(Object)}.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return Objects.hash(type, id, java.util.Arrays.hashCode(data));
    }

    /**
     * Returns a description of the group, with the size of the data instead of its contents.
     *
     * @return the description
     */
    @Override
    public String toString() {
        return "TrackGroup[type=" + type + ", id=" + id + ", data=" + data.length + " bytes]";
    }

    /**
     * Parses the payload of a {@code trgr} box, skipping a child box too short for its header.
     *
     * @param trgr the payload
     * @return the groups, in box order
     */
    static List<TrackGroup> parseAll(BoxCursor trgr) throws MediaException.Malformed {
        var groups = new ArrayList<TrackGroup>();
        while (trgr.hasBox()) {
            var box = trgr.nextBox();
            if (box.remaining() < 8) {
                continue;
            }
            box.fullBoxHeader();
            groups.add(new TrackGroup(FourCc.toString(box.type()), box.u32(), box.rest()));
        }
        return groups;
    }

    /**
     * Writes groups as a {@code trgr} box, or nothing when there are none.
     *
     * @param writer the box writer
     * @param groups the track groups the track belongs to
     */
    static void writeAll(BoxWriter writer, List<TrackGroup> groups) {
        if (groups.isEmpty()) {
            return;
        }
        writer.begin(BoxTypes.TRGR);
        for (var group : groups) {
            writer.beginFull(FourCc.of(group.type), 0, 0);
            writer.u32(group.id);
            writer.bytes(group.data);
            writer.end();
        }
        writer.end();
    }
}
