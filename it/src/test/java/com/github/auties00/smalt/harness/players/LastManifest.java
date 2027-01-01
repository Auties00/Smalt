package com.github.auties00.smalt.harness.players;

import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * What the last manifest of a DASH presentation offers, read from its segment templates (ISO/IEC 23009-1, 5.3.9.4 and
 * 5.3.9.6).
 *
 * @param isStatic whether it is that of a recording
 * @param listed the names of the media segments
 * @param patterns what the names of all segments of its representations look like
 * @param start the time of the oldest segment in seconds, of the representation that starts last
 * @param seconds the time the segments last, of the representation with the shortest
 */
record LastManifest(boolean isStatic, List<String> listed, List<Pattern> patterns, double start, double seconds) {
    static LastManifest of(String text) throws Exception {
        var root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new ByteArrayInputStream(
                text.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
        var listed = new ArrayList<String>();
        var patterns = new ArrayList<Pattern>();
        var starts = new HashMap<String, Double>();
        var seconds = new HashMap<String, Double>();
        var periods = children(root, "Period");
        for (var index = 0; index < periods.size(); index++) {
            var period = periods.get(index);
            var begin = time(period, "start", 0);
            var end = index + 1 < periods.size() ? time(periods.get(index + 1), "start", 0)
                    : time(root, "mediaPresentationDuration", begin);
            var shortest = new HashMap<String, Double>();
            for (var set : children(period, "AdaptationSet")) {
                for (var representation : children(set, "Representation")) {
                    var own = children(representation, "SegmentTemplate");
                    var template = own.isEmpty() ? children(set, "SegmentTemplate").getFirst() : own.getFirst();
                    var media = template.getAttribute("media").replace("$RepresentationID$",
                            representation.getAttribute("id"));
                    patterns.add(Pattern.compile(Pattern.quote(media).replaceAll("\\$(Number|Time)[^$]*\\$",
                            "\\\\E\\\\d+\\\\Q")));
                    var scale = number(template, "timescale", 1);
                    var offset = number(template, "presentationTimeOffset", 0);
                    var number = number(template, "startNumber", 1);
                    var lasts = 0L;
                    var first = -1L;
                    var timelines = children(template, "SegmentTimeline");
                    if (timelines.isEmpty()) {
                        var duration = number(template, "duration", 0);
                        first = offset;
                        lasts = Math.round((end - begin) * scale);
                        for (var at = 0L; at < lasts; at += duration) {
                            listed.add(name(media, number++, offset + at));
                        }
                    } else {
                        var at = 0L;
                        for (var entry : children(timelines.getFirst(), "S")) {
                            at = number(entry, "t", at);
                            first = first < 0 ? at : first;
                            var duration = number(entry, "d", 0);
                            for (var repeat = number(entry, "r", 0); repeat >= 0; repeat--) {
                                listed.add(name(media, number++, at));
                                at += duration;
                                lasts += duration;
                            }
                        }
                    }
                    var kind = set.getAttribute("contentType") + set.getAttribute("mimeType")
                            + representation.getAttribute("mimeType").replaceAll("/.*", "");
                    starts.merge(kind, begin + (double) (first - offset) / scale, Math::min);
                    shortest.merge(kind, (double) lasts / scale, Math::min);
                }
            }
            shortest.forEach((kind, lasts) -> seconds.merge(kind, lasts, Double::sum));
        }
        return new LastManifest(!root.getAttribute("type").equals("dynamic"), listed, patterns,
                starts.values().stream().mapToDouble(Double::doubleValue).max().orElseThrow(),
                seconds.values().stream().mapToDouble(Double::doubleValue).min().orElseThrow());
    }

    /** {@return the segments among some files that the manifest does not list} */
    List<String> unlisted(List<String> files) {
        var names = new TreeSet<>(files);
        names.removeIf(name -> patterns.stream().noneMatch(pattern -> pattern.matcher(name).matches()));
        listed.forEach(names::remove);
        return List.copyOf(names);
    }

    private static String name(String media, long number, long time) {
        var matcher = Pattern.compile("\\$(Number|Time)(%0\\d+d)?\\$").matcher(media);
        return matcher.replaceAll(match -> String.format(match.group(2) == null ? "%d" : match.group(2),
                match.group(1).equals("Number") ? number : time));
    }

    private static double time(Element element, String attribute, double otherwise) {
        var text = element.getAttribute(attribute);
        return text.isEmpty() ? otherwise : Duration.parse(text).toMillis() / 1000.0;
    }

    private static long number(Element element, String attribute, long otherwise) {
        var text = element.getAttribute(attribute);
        return text.isEmpty() ? otherwise : Long.parseLong(text);
    }

    private static List<Element> children(Element parent, String name) {
        var found = new ArrayList<Element>();
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && element.getTagName().equals(name)) {
                found.add(element);
            }
        }
        return found;
    }
}
