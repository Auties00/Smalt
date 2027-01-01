package com.github.auties00.smalt.harness.players;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What the playlists of a low-latency presentation say of its parts, judged without a player: one that runs dry on a busy
 * machine says nothing of who is at fault, but a part that is missing, listed twice, cut or late is a fault whoever plays it.
 */
final class PartList {
    /** One part: its file, the bytes of it that are the part, or -1 for all, and the seconds it lasts. */
    private record Part(String file, long offset, long length, double seconds) {
    }

    private static final Pattern PART = Pattern.compile("#EXT-X-PART:DURATION=([0-9.]+),URI=\"([^\"]+)\"(.*)");
    private static final Pattern RANGE = Pattern.compile("BYTERANGE=\"(\\d+)@(\\d+)\"");

    private PartList() {
        throw new AssertionError();
    }

    /**
     * Returns what is wrong with the parts of one playlist, over all its versions.
     *
     * @param versions the text of each version, in order
     * @param published the files as they are at the end
     * @param seconds how long the presentation lasts
     * @return the first faults, none if the parts are right
     */
    static List<String> faults(List<String> versions, Published published, double seconds) {
        var faults = new ArrayList<String>();
        var all = new ArrayList<Part>();
        for (var version = 0; version < versions.size(); version++) {
            var name = "version " + (version + 1) + " of " + versions.size() + ": ";
            var parts = new ArrayList<Part>();
            var segment = new ArrayList<Part>();
            var lasts = 0.0;
            var range = "";
            for (var line : versions.get(version).lines().toList()) {
                var match = PART.matcher(line);
                if (match.matches()) {
                    var bytes = RANGE.matcher(match.group(3));
                    var ranged = bytes.find();
                    segment.add(new Part(match.group(2), ranged ? Long.parseLong(bytes.group(2)) : -1, ranged ? Long.parseLong(
                            bytes.group(1)) : -1, Double.parseDouble(match.group(1))));
                } else if (line.startsWith("#EXTINF:")) {
                    lasts = Double.parseDouble(line.substring(8).split(",")[0]);
                } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                    range = line.substring(17);
                } else if (!line.isBlank() && !line.startsWith("#")) {
                    if (!segment.isEmpty()) {
                        var sum = segment.stream().mapToDouble(Part::seconds).sum();
                        if (Math.abs(sum - lasts) > 0.002) {
                            faults.add(name + "the parts of a segment of " + lasts + " s last " + sum + " s");
                        }
                        var first = segment.getFirst();
                        if (first.offset >= 0 && !range.equals(segment.stream().mapToLong(Part::length).sum() + "@" + first.offset)) {
                            faults.add(name + "the parts of a segment begin at " + first.offset + " and are not its bytes " + range);
                        }
                    }
                    parts.addAll(segment);
                    segment.clear();
                }
            }
            parts.addAll(segment);
            for (var index = 1; index < parts.size(); index++) {
                var before = parts.get(index - 1);
                var part = parts.get(index);
                if (part.offset >= 0 && part.file.equals(before.file) && part.offset != before.offset + before.length) {
                    faults.add(name + "a part begins at byte " + part.offset + ", the one before it ends at " + (before.offset
                            + before.length));
                }
            }
            // a later version goes on where the one before it ended
            if (!all.isEmpty() && !parts.isEmpty()) {
                var at = parts.indexOf(all.getLast());
                if (at < 0 || at + 1 > all.size() || !parts.subList(0, at + 1).equals(all.subList(all.size() - at - 1, all.size()))) {
                    faults.add(name + "its parts do not go on from those of the version before");
                    continue;
                }
                all.addAll(parts.subList(at + 1, parts.size()));
            } else {
                all.addAll(parts);
            }
        }
        for (var part : all) {
            var file = published.file(part.file);
            if (file != null && (file.bytes().length == 0 || part.offset + part.length > file.bytes().length)) {
                faults.add("a part ends at byte " + (part.offset + part.length) + " of " + part.file + ", which has "
                        + file.bytes().length);
            }
        }
        var sum = all.stream().mapToDouble(Part::seconds).sum();
        if (Math.abs(sum - seconds) > 0.1) {
            faults.add("the parts last " + sum + " s, the presentation " + seconds);
        }
        return faults;
    }
}
