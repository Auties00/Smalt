package com.github.auties00.smalt.image.support;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.image.RasterTesting;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs ImageMagick as a black-box reference decoder on files the tests write.
 */
public final class ImageMagick {
    private static final AtomicInteger FILES = new AtomicInteger();

    private ImageMagick() {
    }

    /** Writes a file of an extension to the test scratch directory and returns its path. */
    public static Path write(String extension, byte[] data) throws IOException {
        return RasterTesting.write("magick-" + FILES.incrementAndGet() + "." + extension, data);
    }

    /** {@return the ImageMagick command: {@code magick}, or {@code convert} where it is not the Windows disk tool} */
    private static String command() {
        if (Oracle.find("magick").isPresent()) {
            return "magick";
        }
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
                && Oracle.find("convert").isPresent()) {
            return "convert";
        }
        Oracle.assume("magick");
        return "magick";
    }

    /** Runs ImageMagick with arguments and returns its standard output. */
    public static byte[] run(String... arguments) throws IOException {
        return Oracle.run(command(), Duration.ofMinutes(2), null, new ArrayList<>(List.of(arguments)));
    }
}
