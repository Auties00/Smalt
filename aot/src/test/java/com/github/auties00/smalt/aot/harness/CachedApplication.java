package com.github.auties00.smalt.aot.harness;

import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.aot.TrainingMedia;
import com.github.auties00.smalt.io.MediaSource;

import java.util.Arrays;

/** The application of {@link CacheTest}: it encodes a picture and decodes it again. */
public final class CachedApplication {
    private CachedApplication() {
        throw new AssertionError();
    }

    /** Runs the application. */
    public static void main(String[] arguments) throws Exception {
        var picture = TrainingMedia.video(160, 96, 1).getFirst();
        var file = Images.encode(picture, ImageFormat.WEBP, ImageEncoderOptions.defaults());
        var decoded = Images.decode(MediaSource.of(file), ImageDecoderOptions.defaults()).picture();
        System.out.println();
        System.out.println(Child.RESULT + file.length + " " + Arrays.hashCode(file) + " " + decoded.width() + "x"
                + decoded.height());
    }
}
