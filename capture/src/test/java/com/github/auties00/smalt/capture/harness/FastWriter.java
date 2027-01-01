package com.github.auties00.smalt.capture.harness;

import com.github.auties00.smalt.capture.VirtualCameraSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;

/**
 * Writes numbered pictures to a virtual camera faster than its reader takes them, and counts what the session says it
 * dropped: a picture its write refused, or one the session counts.
 */
public final class FastWriter {
    /** The size of the pictures. */
    public static final int WIDTH = 64;

    /** The size of the pictures. */
    public static final int HEIGHT = 48;

    private final VirtualCameraSession session;

    private long refused;

    private int written;

    public FastWriter(VirtualCameraSession session) {
        this.session = session;
    }

    /** Writes the next picture, all of one luma: its number plus 16, on a circle of 200. */
    public void write() {
        var picture = YuvPicture.allocate(WIDTH, HEIGHT, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED);
        Arrays.fill(picture.y(), luma(written));
        Arrays.fill(picture.u(), (byte) 128);
        Arrays.fill(picture.v(), (byte) 128);
        written++;
        try {
            session.write(picture);
        } catch (CaptureException refusal) {
            refused++;
        }
    }

    /** Returns the luma of a picture by its number. */
    public static byte luma(int number) {
        return (byte) (16 + number % 200);
    }

    /** Returns whether a frame, luma first and both chromas after it, is the picture of a number. */
    public static boolean isPicture(byte[] frame, int number) {
        for (var index = 0; index < frame.length; index++) {
            if (frame[index] != (index < WIDTH * HEIGHT ? luma(number) : (byte) 128)) {
                return false;
            }
        }
        return frame.length == WIDTH * HEIGHT * 3 / 2;
    }

    /**
     * Returns where the numbers a reader saw do not go on by one: how many pictures are missing there, or, as a number below
     * zero, how far back from the next one it was. The numbers count on a circle, and half of it is far more than the buffers of
     * a driver hold.
     *
     * @param numbers the numbers of the pictures, on the circle of 200
     */
    public static List<Integer> gaps(List<Integer> numbers) {
        var gaps = new ArrayList<Integer>();
        // the latest picture there was: a repeated one does not take back what was seen
        var latest = numbers.isEmpty() ? 0 : numbers.getFirst();
        for (var number : numbers.subList(Math.min(1, numbers.size()), numbers.size())) {
            var step = Math.floorMod(number - latest + 99, 200) - 99;
            if (step != 1) {
                gaps.add(step - 1);
            }
            latest = step > 0 ? number : latest;
        }
        return gaps;
    }

    /** {@return the pictures written} */
    public int written() {
        return written;
    }

    /** {@return the pictures the session reports as dropped} */
    public long reported() {
        return refused + dropped(session).orElse(0);
    }

    /**
     * Returns the count of dropped pictures of a session whose type has one, as the compressed capture sessions do.
     *
     * @param session the session
     * @return the count, or empty while virtual cameras have none
     */
    static OptionalLong dropped(VirtualCameraSession session) {
        try {
            return OptionalLong.of(((Number) VirtualCameraSession.class.getMethod("dropped").invoke(session)).longValue());
        } catch (NoSuchMethodException missing) {
            return OptionalLong.empty();
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
