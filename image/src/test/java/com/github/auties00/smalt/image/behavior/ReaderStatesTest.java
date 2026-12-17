package com.github.auties00.smalt.image.behavior;

import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.png.PngDecoder;
import com.github.auties00.smalt.testkit.io.ReaderStates;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks for every animation and page reader of the module that its state holds everything that moves while it reads,
 * so that an interrupted call can put it back.
 */
@DisplayName("the state of every animation and page reader")
class ReaderStatesTest {
    private static final String CANVAS = "the canvas, drawn after the last wait of a call or drawn anew by the next one";

    private static final String SCRATCH = "scratch memory, written before it is read in every call";

    private static final Map<String, Map<String, String>> NAMED = Map.of(
            "ApngAnimationReader", named(Map.of(CANVAS, List.of("canvasPixels", "canvasWide", "saved"), SCRATCH,
                    List.of("frameBuffer", "frameWide"))),
            "WebpAnimationReader", named(Map.of(CANVAS, List.of("current", "previousDisposed"))));

    private static Map<String, String> named(Map<String, List<String>> fields) {
        var named = new HashMap<String, String>();
        fields.forEach((reason, names) -> names.forEach(name -> named.put(name, reason)));
        return named;
    }

    @Test
    @DisplayName("is saved and restored whole")
    void complete() throws IOException, URISyntaxException {
        var references = Map.of("JxlAnimationReader", Map.<String, Object>of("pending",
                new AnimationFrame(RgbaPicture.allocate(1, 1, true), 0, 0)));
        var problems = new ArrayList<String>();
        for (var reader : ReaderStates.implementations(PngDecoder.class, AnimationReader.class, PageReader.class)) {
            try {
                ReaderStates.assertComplete(reader, NAMED.getOrDefault(reader.getSimpleName(), Map.of()),
                        references.getOrDefault(reader.getSimpleName(), Map.of()));
            } catch (AssertionError | IllegalAccessException exception) {
                problems.add(reader.getSimpleName() + ": " + exception.getMessage());
            }
        }
        assertEquals(List.of(), problems);
    }
}
