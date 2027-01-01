package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.harness.join.AudioJoinTest;
import com.github.auties00.smalt.harness.join.VideoJoinTest;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Streams that start late or lose, cut, damage or swap one packet, anywhere in them. The rules and the streams are those
 * of the join check, which tries some places of every stream; here it is any place.
 */
final class DamageDomain {
    private static final List<String> PICTURES = VideoJoinTest.streams();
    private static final List<String> SOUNDS = AudioJoinTest.streams();

    static final Domain DOMAIN = new Domain("damage", List.of(
            new Field("stream", Stream.concat(PICTURES.stream(), SOUNDS.stream()).toList()),
            new Field("change", Arrays.stream(VideoJoinTest.Change.values()).map(change -> change.name().toLowerCase(
                    Locale.ROOT)).toList()),
            Field.upTo("place", 256)), DamageDomain::settle, DamageDomain::run);

    private DamageDomain() {
        throw new AssertionError();
    }

    private static Description settle(Description description) {
        // no format of sound allows packets in another order, and the join check does not try it
        return description.choice("stream") >= PICTURES.size() && description.get("change").equals("swapped")
                ? description.with("change", "lost") : description;
    }

    private static void run(Description description, Trial trial) throws Exception {
        var stream = description.choice("stream");
        var change = VideoJoinTest.Change.values()[description.choice("change")];
        var place = description.place("place");
        var name = description.get("change");
        trial.made(List.of(stream < PICTURES.size() ? VideoJoinTest.file(stream) : AudioJoinTest.file(stream - PICTURES.size())));
        if (stream < PICTURES.size()) {
            trial.step(name, PICTURES.get(stream), "join", "video-" + name + ":" + PICTURES.get(stream), run ->
                    VideoJoinTest.fault(run, stream, change, place,
                    trial.asks()));
        } else {
            // how far two right decoders differ is measured with ffmpeg, so without it there is no rule
            var sound = SOUNDS.get(stream - PICTURES.size());
            trial.step(name, sound, "join", "audio-" + name + ":" + sound, run -> AudioJoinTest.fault(run, stream
                    - PICTURES.size(), change, place));
        }
    }
}
