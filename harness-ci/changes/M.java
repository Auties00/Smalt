package com.github.auties00.smalt.mut;

/** Switch of the planted changes. */
public final class M {
    public static int ON = Integer.parseInt(System.getenv().getOrDefault("SMALT_MUT", "-1"));
    public static String FILES = System.getenv().getOrDefault("SMALT_MUT_FILES", "");
    public static volatile boolean REACHED;
    private static final String LOG = System.getenv("SMALT_MUT_LOG");
    private static final int[] SEEN = new int[1000];
    private static volatile int epoch = 1;
    private static volatile String where = "start";

    private M() {
    }

    public static synchronized String at(String name) {
        var old = where;
        where = name;
        epoch++;
        return old;
    }

    public static void note(String text) {
        if (LOG != null) {
            write("U\t" + text + "\t" + where);
        }
    }

    private static synchronized void write(String line) {
        try {
            java.nio.file.Files.writeString(java.nio.file.Path.of(LOG + "-" + ProcessHandle.current().pid()), line + "\n",
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    private static void hit(int id) {
        if (id == ON) {
            REACHED = true;
        }
        if (LOG != null && SEEN[id] != epoch) {
            SEEN[id] = epoch;
            write("H\t" + id + "\t" + where);
        }
    }

    public static boolean keep(int id) {
        hit(id);
        return ON != id;
    }

    public static boolean not(int id, boolean value) {
        hit(id);
        return (ON == id) != value;
    }

    public static int change(int id, int value) {
        hit(id);
        return ON == id ? value + 1 : value;
    }

    public static long change(int id, long value) {
        hit(id);
        return ON == id ? value + 1 : value;
    }

    public static short change(int id, short value) {
        hit(id);
        return ON == id ? (short) (value + 1) : value;
    }

    public static byte change(int id, byte value) {
        hit(id);
        return ON == id ? (byte) (value + 1) : value;
    }

    public static char change(int id, char value) {
        hit(id);
        return ON == id ? (char) (value + 1) : value;
    }

    public static float change(int id, float value) {
        hit(id);
        return ON == id ? value * 1.25f + 0.01f : value;
    }

    public static double change(int id, double value) {
        hit(id);
        return ON == id ? value * 1.25 + 0.01 : value;
    }
}
