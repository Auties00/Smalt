package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.VideoDevices;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Skip;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;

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
                            case "SHOOT" -> shoot(frame, Integer.parseInt(part[1]));
                        }
                        System.out.println("DONE " + part[0]); System.out.flush();
                    }
                    System.exit(0);
                }
                /**
                 * Takes pictures of the window with the JDK's own Robot and says for each how long before the call began and
                 * before it returned the time in it was painted: the screen shows a painting no sooner than the first tells.
                 */
                static void shoot(Frame frame, int count) throws Exception {
                    var robot = new Robot();
                    var ages = new StringBuilder("SHOT");
                    for (var shot = 0; shot < count; shot++) {
                        var before = System.nanoTime() / 1_000_000;
                        var picture = robot.createScreenCapture(frame.getBounds());
                        var after = System.nanoTime() / 1_000_000;
                        long time = 0;
                        for (var bit = 0; bit < 24; bit++) {
                            int x = (2 * bit + 1) * picture.getWidth() / 48, set = picture.getRGB(x, picture.getHeight() / 12) & 255, inverse = picture.getRGB(x, picture.getHeight() / 4) & 255;
                            if (Math.abs(set - inverse) < 150) time = Long.MIN_VALUE; else if (set > inverse) time |= 1L << bit;
                        }
                        if (time >= 0) ages.append(" ").append((before - time) & 0xFFFFFF).append(":").append((after - time) & 0xFFFFFF);
                        Thread.sleep(20);
                    }
                    System.out.println(ages); System.out.flush();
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

    /**
     * Has the JDK's Robot, which owes nothing to Smalt, measure how late this machine shows what is painted.
     *
     * @return for each picture the least and the most milliseconds between the painting and the picture; the least is
     *         negative for a painting during the call
     */
    List<long[]> shots(int count) throws IOException, InterruptedException {
        say("SHOOT " + count);
        var shots = Arrays.stream(await("SHOT", 60).split(" ")).filter(shot -> !shot.isEmpty()).map(shot -> Arrays.stream(shot.split(":"))
                // painted after the call began: the count of 24 bits went below zero
                .mapToLong(age -> Long.parseLong(age) << 64 - BITS >> 64 - BITS).toArray()).toList();
        await("DONE SHOOT", 20);
        return shots;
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
