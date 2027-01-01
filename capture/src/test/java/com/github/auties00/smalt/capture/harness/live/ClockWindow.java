package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.VideoDevices;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Skip;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A window that paints the time every ten milliseconds, so that each captured picture tells when it was painted, over
 * a field of random black and white pixels, which tells where in the window a part of it is from. It may play bursts
 * of noise, and paints a white block while one sounds.
 *
 * <p>It never takes the focus. Its content is all that the checks capture.
 */
final class ClockWindow extends Child {
    static final int WIDTH = 384;

    static final int HEIGHT = 240;

    /** The width the window is given to change its size. */
    static final int LARGE_WIDTH = 480;

    /** The place and size of the field in the window. */
    static final int FIELD_Y = 120;

    static final int FIELD_WIDTH = 200;

    static final int FIELD_HEIGHT = 100;

    private static final int BITS = 24;

    private static final AtomicInteger KEPT = new AtomicInteger();

    private static final String SOURCE = """
            import java.awt.*;
            import java.awt.image.BufferedImage;
            import java.util.SplittableRandom;
            import javax.sound.sampled.*;
            public class SmaltHarnessClock {
                static volatile boolean flash, closed;
                static volatile boolean stopped;
                public static void main(String[] a) throws Exception {
                    int x = Integer.parseInt(a[1]), y = Integer.parseInt(a[2]);
                    var field = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
                    var random = new SplittableRandom(77);
                    for (var j = 0; j < 100; j++) for (var i = 0; i < 200; i++) field.setRGB(i, j, random.nextBoolean() ? 0xFFFFFF : 0);
                    var frames = new Frame[1];
                    try {
                        EventQueue.invokeAndWait(() -> {
                            var frame = new Frame(a[0]);
                            frame.setUndecorated(true);
                            // shown without taking the focus; a window that cannot take it is one Windows Graphics Capture refuses
                            frame.setAutoRequestFocus(false);
                            frame.setAlwaysOnTop(true);
                            frame.setIgnoreRepaint(true);
                            frame.setBounds(x, y, 384, 240);
                            frame.setVisible(true);
                            frame.createBufferStrategy(2);
                            frames[0] = frame;
                        });
                    } catch (Throwable failure) { System.out.println("UNAVAILABLE " + failure); return; }
                    var frame = frames[0];
                    var painter = new Thread(() -> {
                        while (!closed) {
                            try {
                                if (!stopped && (frame.getExtendedState() & Frame.ICONIFIED) == 0) synchronized (SmaltHarnessClock.class) {
                                    int w = frame.getWidth(), h = frame.getHeight();
                                    var strategy = frame.getBufferStrategy();
                                    var g = strategy.getDrawGraphics();
                                    var time = System.nanoTime() / 1_000_000;
                                    g.setColor(Color.GRAY); g.fillRect(0, 0, w, h);
                                    for (var bit = 0; bit < 24; bit++) {
                                        var set = (time >> bit & 1) != 0;
                                        int from = bit * w / 24, to = (bit + 1) * w / 24;
                                        g.setColor(set ? Color.WHITE : Color.BLACK); g.fillRect(from, 0, to - from, h / 6);
                                        g.setColor(set ? Color.BLACK : Color.WHITE); g.fillRect(from, h / 6, to - from, h / 6);
                                    }
                                    g.setColor(new Color(200, 40, 40)); g.fillRect(0, h / 3, w / 2, h / 3);
                                    g.setColor(new Color(40, 40, 200)); g.fillRect(w / 2, h / 3, w / 2, h / 3);
                                    g.drawImage(field, 0, 120, null);
                                    g.setColor(flash ? Color.WHITE : Color.BLACK); g.fillRect(w * 3 / 4, h / 2, w / 4, h / 2);
                                    g.dispose();
                                    strategy.show();
                                    Toolkit.getDefaultToolkit().sync();
                                }
                                Thread.sleep(10);
                            } catch (InterruptedException e) { return; } catch (RuntimeException resizing) { }
                        }
                    });
                    painter.setPriority(Thread.MAX_PRIORITY);
                    painter.start();
                    Thread.sleep(500);
                    System.out.println("READY"); System.out.flush();
                    var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                    for (var line = in.readLine(); line != null; line = in.readLine()) {
                        var part = line.split(" ", 2);
                        switch (part[0]) {
                            case "MOVE", "SIZE" -> { var n = part[1].split(" "); int p = Integer.parseInt(n[0]), q = Integer.parseInt(n[1]);
                                if (part[0].equals("MOVE")) EventQueue.invokeAndWait(() -> frame.setLocation(p, q));
                                // the painter and the window agree on the size again before it paints on
                                else synchronized (SmaltHarnessClock.class) { EventQueue.invokeAndWait(() -> frame.setSize(p, q));
                                    for (var again = 0; ; again++) try { frame.createBufferStrategy(2); break; } catch (IllegalStateException early) { if (again == 20) throw early; Thread.sleep(50); } } }
                            case "MINIMIZE" -> EventQueue.invokeAndWait(() -> frame.setExtendedState(Frame.ICONIFIED));
                            case "RESTORE" -> EventQueue.invokeAndWait(() -> frame.setExtendedState(Frame.NORMAL));
                            case "FREEZE" -> stopped = true;
                            case "WHERE" -> { var at = frame.getLocationOnScreen(); System.out.println("AT " + at.x + " " + at.y + " " + frame.getWidth() + " " + frame.getHeight()); }
                            case "DISPOSE" -> { closed = true; painter.join(); EventQueue.invokeAndWait(frame::dispose); }
                            case "BEEP" -> beep(part[1]);
                        }
                        System.out.println("DONE " + part[0]); System.out.flush();
                    }
                    System.exit(0);
                }
                /** Plays a tenth of a second of noise after pauses of 0.6 to 1.4 seconds, no two alike, and flashes while the line says it is played. */
                static void beep(String device) throws Exception {
                    var format = new AudioFormat(48000, 16, 2, true, false);
                    var info = new DataLine.Info(SourceDataLine.class, format);
                    SourceDataLine line = null;
                    for (var mixer : AudioSystem.getMixerInfo()) if (line == null && mixer.getName().startsWith(device) && AudioSystem.getMixer(mixer).isLineSupported(info)) line = (SourceDataLine) AudioSystem.getMixer(mixer).getLine(info);
                    if (line == null) throw new IllegalStateException("no output " + device);
                    line.open(format, 48000 / 5 * 4);
                    // twenty bursts, by the frames they begin at
                    var gaps = new SplittableRandom(6);
                    var starts = new int[20];
                    for (var i = 0; i < starts.length; i++) starts[i] = (i == 0 ? 0 : starts[i - 1]) + 28800 + gaps.nextInt(38400);
                    var length = (starts[19] / 480 + 60) * 480;
                    var sound = new byte[length * 4];
                    var random = new SplittableRandom(5);
                    for (var start : starts) for (var i = 0; i < 4800 * 2; i++) { var s = (short) ((random.nextDouble() * 2 - 1) * 1000); sound[start * 4 + 2 * i] = (byte) s; sound[start * 4 + 2 * i + 1] = (byte) (s >> 8); }
                    var target = line;
                    var player = new Thread(() -> { target.start(); while (!closed) for (var at = 0; at < sound.length && !closed; at += 1920) target.write(sound, at, 1920); });
                    player.setPriority(Thread.MAX_PRIORITY); player.setDaemon(true); player.start();
                    var watcher = new Thread(() -> { while (!closed) { var at = target.getLongFramePosition(); var on = false; for (var start : starts) on |= at % length >= start && at % length < start + 4800; flash = on; try { Thread.sleep(2); } catch (InterruptedException e) { return; } } });
                    watcher.setPriority(Thread.MAX_PRIORITY); watcher.setDaemon(true); watcher.start();
                }
            }
            """;

    private final String title;

    private ClockWindow(String title, int x, int y) throws IOException {
        super("SmaltHarnessClock", SOURCE, List.of("-Dsun.java2d.uiScale=1", "-Djava.awt.headless=false"),
                List.of(title, Integer.toString(x), Integer.toString(y)), Map.of());
        this.title = title;
    }

    /** Shows a window at a place of the desktop, or skips the case where none can be shown. */
    static ClockWindow show(int x, int y) throws IOException, InterruptedException {
        var window = new ClockWindow("smalt-harness-" + UUID.randomUUID().toString().substring(0, 8), x, y);
        try {
            window.await("READY", 60);
            return window;
        } catch (IllegalStateException unavailable) {
            window.close();
            Skip.unlessDevice(false, "window", "the test window cannot be shown: " + unavailable.getMessage());
            throw unavailable;
        }
    }

    /** Has the window do something and waits until it did. */
    void ask(String command) throws IOException, InterruptedException {
        say(command);
        await("DONE " + command.split(" ")[0], 20);
    }

    /** Returns the window's own word of its place and size: x, y, width and height. */
    int[] where() throws IOException, InterruptedException {
        say("WHERE");
        var place = Arrays.stream(await("AT", 20).split(" ")).mapToInt(Integer::parseInt).toArray();
        await("DONE WHERE", 20);
        return place;
    }

    /** Returns the window as the library lists it. */
    CaptureDevice.Window find() throws CaptureException, InterruptedException {
        for (var attempt = 0; attempt < 100; attempt++) {
            var found = VideoDevices.windows().stream().filter(window -> window.name().equals(title)).findFirst();
            if (found.isPresent()) {
                return found.get();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the test window is not listed");
    }

    /**
     * Reads the time painted in a picture of the whole window, at any size.
     *
     * @param picture the picture
     * @return the milliseconds, of which the low 24 bits are painted, or -1 when the picture is not the window's
     */
    static long time(YuvPicture picture) {
        var value = 0L;
        for (var bit = 0; bit < BITS; bit++) {
            var x = (2 * bit + 1) * picture.width() / (2 * BITS);
            var set = luma(picture, x, picture.height() / 12);
            var inverse = luma(picture, x, picture.height() / 4);
            // limited range: black is 16 and white 235, and scaling blurs the edges only
            if (Math.abs(set - inverse) < 150) {
                return -1;
            }
            value |= set > inverse ? 1L << bit : 0;
        }
        return value;
    }

    /**
     * How far apart the two paintings of a picture of PrintWindow may be, in milliseconds: the most that a program without Smalt
     * got on a hosted machine, {@code print-window.ps1}. The window paints every 10, later where the machine is busy.
     */
    static final int TORN_MILLIS = 64;

    /**
     * Returns the two times of a picture that the system put together from two paintings next to each other: the later one above,
     * which was being drawn, one seam, and the earlier one under it to the end. One or two rows at the seam may take some bits from
     * the one and some from the other.
     *
     * @param picture the picture
     * @return the earlier time and the later one, or null for every other picture
     */
    static long[] seam(YuvPicture picture) {
        var rows = new long[picture.height() / 3];
        for (var row = 0; row < rows.length; row++) {
            for (var bit = 0; bit < BITS; bit++) {
                rows[row] |= luma(picture, (2 * bit + 1) * picture.width() / (2 * BITS), row) > 128 != row >= picture.height() / 6 ? 1L << bit : 0;
            }
        }
        var later = rows[0];
        var earlier = rows[rows.length - 1];
        // not modulo 24 bits: a picture of one color, all bits clear above and set below, would be one of 1 ms
        var apart = later - earlier;
        if (apart <= 0 || apart > TORN_MILLIS) {
            return null;
        }
        var from = 0;
        while (rows[from] == later) {
            from++;
        }
        var to = rows.length;
        while (rows[to - 1] == earlier) {
            to--;
        }
        for (var row = from; row < to; row++) {
            if (to - from > 3 || ((rows[row] ^ later) & (rows[row] ^ earlier)) != 0) {
                return null;
            }
        }
        return new long[]{earlier, later};
    }

    /**
     * Returns whether a torn picture shows below the painted time what a whole one shows there, which is the same in every
     * painting: the patches, the field and the block. PrintWindow copies the pixels, so none may be off.
     *
     * @param torn the luma of the torn picture
     * @param whole that of a whole picture of the same size
     * @param width their width
     */
    static boolean sameBelow(byte[] torn, byte[] whole, int width) {
        var from = torn.length / width / 3 * width;
        return torn.length == whole.length && Arrays.equals(torn, from, torn.length, whole, from, whole.length);
    }

    /** {@return what the rows of a picture say that shows no one time: the paintings it is put together from, or nothing of them} */
    static String torn(YuvPicture picture) {
        var times = new ArrayList<Long>();
        for (var row = 0; row < picture.height() / 3; row++) {
            var value = 0L;
            for (var bit = 0; bit < BITS; bit++) {
                value |= luma(picture, (2 * bit + 1) * picture.width() / (2 * BITS), row) > 128 != row >= picture.height() / 6 ? 1L << bit : 0;
            }
            if (times.isEmpty() || times.getLast() != value) {
                times.add(value);
            }
        }
        var least = times.stream().mapToLong(Long::longValue).min().orElse(0);
        var most = times.stream().mapToLong(Long::longValue).max().orElse(0);
        return most - least < 1_000 ? times.size() + " pieces, painted within " + (most - least) + " ms" : "no painting of the window";
    }

    /** {@return the title of the window} */
    String title() {
        return title;
    }

    /**
     * Returns how far the two colored patches are off in a picture, in steps of the chroma: red (200, 40, 40) and blue
     * (40, 40, 200) by the BT.709 matrix in limited range, which the README names.
     */
    static int colorError(YuvPicture picture) {
        var row = picture.height() * 5 / 12 / 2;
        var left = row * picture.uvStride() + picture.width() / 4 / 2;
        var right = row * picture.uvStride() + picture.width() * 5 / 8 / 2;
        return Math.max(Math.max(Math.abs((picture.u()[left] & 0xFF) - 112), Math.abs((picture.v()[left] & 0xFF) - 198)),
                Math.max(Math.abs((picture.u()[right] & 0xFF) - 198), Math.abs((picture.v()[right] & 0xFF) - 122)));
    }

    /** Returns how long ago a painted time was, in milliseconds. */
    static long age(long time, long nowNanos) {
        return (nowNanos / 1_000_000 - time) & (1 << BITS) - 1;
    }

    /** {@return whether a picture of the whole window shows the block that is white while a burst sounds} */
    static boolean flash(YuvPicture picture) {
        return luma(picture, picture.width() * 7 / 8, picture.height() * 3 / 4) > 128;
    }

    /**
     * Returns where in the field a picture is from.
     *
     * @param luma a picture of a part of the field, one byte for each pixel
     * @param width its width
     * @param x the column it should start at
     * @param y the row it should start at
     * @return its distance from there in x and y, and the share of its pixels that fit, in thousandths
     */
    static int[] place(byte[] luma, int width, int x, int y) {
        var random = new SplittableRandom(77);
        var field = new boolean[FIELD_HEIGHT][FIELD_WIDTH];
        for (var row : field) {
            for (var column = 0; column < row.length; column++) {
                row[column] = random.nextBoolean();
            }
        }
        var height = luma.length / width;
        var best = new int[]{0, 0, -1};
        for (var dy = -8; dy <= 8; dy++) {
            for (var dx = -8; dx <= 8; dx++) {
                var fits = 0;
                for (var row = 0; row < height; row++) {
                    for (var column = 0; column < width; column++) {
                        var fieldY = y + dy + row;
                        var fieldX = x + dx + column;
                        if (fieldY >= 0 && fieldY < FIELD_HEIGHT && fieldX >= 0 && fieldX < FIELD_WIDTH
                            && field[fieldY][fieldX] == (luma[row * width + column] & 0xFF) > 128) {
                            fits++;
                        }
                    }
                }
                if (fits * 1000 / luma.length > best[2]) {
                    best = new int[]{dx, dy, fits * 1000 / luma.length};
                }
            }
        }
        return best;
    }

    /** Keeps the luma of a picture beside the reports, {@code target/harness/pictures}, 60 at most. */
    static void keep(byte[] luma, int width, String name) {
        var number = KEPT.incrementAndGet();
        if (number > 60) {
            return;
        }
        var image = new BufferedImage(width, luma.length / width, BufferedImage.TYPE_BYTE_GRAY);
        image.getRaster().setDataElements(0, 0, width, luma.length / width, luma);
        try {
            var folder = Files.createDirectories(Path.of("target", "harness", "pictures"));
            ImageIO.write(image, "png", folder.resolve(ProcessHandle.current().pid() + "-%02d-%s.png".formatted(number, name)).toFile());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** Returns the luma of a picture without the padding of its rows. */
    static byte[] luma(YuvPicture picture) {
        var luma = new byte[picture.width() * picture.height()];
        for (var row = 0; row < picture.height(); row++) {
            System.arraycopy(picture.y(), row * picture.yStride(), luma, row * picture.width(), picture.width());
        }
        return luma;
    }

    private static int luma(YuvPicture picture, int x, int y) {
        return picture.y()[y * picture.yStride() + x] & 0xFF;
    }
}
