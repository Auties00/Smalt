package com.github.auties00.smalt.mpeg.behavior;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.heic.HeicDecoder;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.io.ReaderStates;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks for every animation and page reader of the module that its state holds everything that moves while it reads,
 * so that an interrupted call can put it back.
 */
@DisplayName("the state of every animation and page reader")
class ReaderStatesTest {
    private static final Map<String, Map<String, String>> NAMED = Map.of("SequenceReader", Map.of(
            "colorBase", "where the sequence starts, which stays true once it is found",
            "wide", "set at the start of every call, always to the same value"));

    @Test
    @DisplayName("is saved and restored whole")
    void complete() throws IOException, MediaException, URISyntaxException, InterruptedException,
            IllegalAccessException {
        // what a reader refers to after a seek
        var sink = MediaSink.memory();
        try (var writer = Images.openAnimationWriter(ImageFormat.HEIC, 32, 32, sink)) {
            for (var frame = 0; frame < 2; frame++) {
                writer.write(RgbaPicture.allocate(32, 32, false), 40_000);
            }
            writer.finish();
        }
        Map<String, Map<String, Object>> references;
        try (var reader = Images.openAnimation(MediaSource.of(sink.toByteArray()))) {
            reader.seek(40_000);
            references = Map.of(reader.getClass().getSimpleName(), ReaderStates.references(reader));
        }
        var problems = new ArrayList<String>();
        for (var reader : ReaderStates.implementations(HeicDecoder.class, AnimationReader.class, PageReader.class)) {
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
