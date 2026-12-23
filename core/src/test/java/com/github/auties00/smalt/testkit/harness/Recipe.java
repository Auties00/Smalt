package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * How a file of the corpus is made. A recipe is cheap to create and names its file by what makes it: {@link Corpus#file}
 * runs it once and keeps the result. Instances are immutable and thread-safe.
 */
public abstract sealed class Recipe {
    /** Makes a file with Smalt, or by editing bytes. */
    @FunctionalInterface
    public interface Maker {
        /**
         * Writes the file.
         *
         * @param inputs the files of the input recipes
         * @param output the file to write
         */
        void make(List<Path> inputs, Path output) throws Exception;
    }

    /** Keeps the random serial numbers and identifiers, and the time, out of the files ffmpeg writes. */
    private static final List<String> REPRODUCIBLE = List.of("-fflags", "+bitexact");

    private final String extension;
    private final List<Recipe> inputs;

    private Recipe(String extension, List<Recipe> inputs) {
        this.extension = extension;
        this.inputs = List.copyOf(inputs);
    }

    /**
     * Returns a recipe that runs an outside tool.
     *
     * @param tool the tool
     * @param extension the extension of the file
     * @param inputs the files the command reads
     * @param arguments the arguments, in which <code>{0}</code>, <code>{1}</code> and so on stand for the inputs and
     *        <code>{out}</code> for the file to write
     * @return the recipe
     */
    public static Recipe tool(Oracle.Tool tool, String extension, List<Recipe> inputs, String... arguments) {
        return new Command(tool, extension, inputs, List.of(arguments));
    }

    /**
     * Returns a recipe that runs ffmpeg on generated input.
     *
     * @param extension the extension of the file, which selects the muxer
     * @param arguments the arguments before the output file
     * @return the recipe
     */
    public static Recipe ffmpeg(String extension, String... arguments) {
        var all = new ArrayList<>(List.of("-v", "error", "-y"));
        all.addAll(List.of(arguments));
        all.addAll(REPRODUCIBLE);
        all.add("{out}");
        return new Command(Oracle.Tool.FFMPEG, extension, List.of(), all);
    }

    /**
     * Returns a recipe that runs ffmpeg on the file of this one.
     *
     * @param extension the extension of the file, which selects the muxer
     * @param arguments the arguments between the input and the output file, for example {@code -c copy}
     * @return the recipe
     */
    public Recipe then(String extension, String... arguments) {
        return looped(1, extension, arguments);
    }

    /**
     * Returns a recipe that repeats the file of this one with ffmpeg, which makes a long file in seconds when the
     * packets are copied. The timestamps are those ffmpeg gives the repeats, so the seams may be a little irregular;
     * the {@code setts} bitstream filter makes them regular.
     *
     * @param times how often the file is played
     * @param extension the extension of the file, which selects the muxer
     * @param arguments the arguments between the input and the output file
     * @return the recipe
     */
    public Recipe looped(int times, String extension, String... arguments) {
        var all = new ArrayList<>(List.of("-v", "error", "-y"));
        if (times > 1) {
            all.addAll(List.of("-stream_loop", Integer.toString(times - 1)));
        }
        all.addAll(List.of("-i", "{0}"));
        all.addAll(List.of(arguments));
        all.addAll(REPRODUCIBLE);
        all.add("{out}");
        return new Command(Oracle.Tool.FFMPEG, extension, List.of(this), all);
    }

    /**
     * Returns a recipe that runs Java code. The file is made again whenever a class of Smalt changes.
     *
     * @param name what the code makes, with every parameter that changes the file
     * @param extension the extension of the file
     * @param inputs the files the code reads
     * @param maker the code, which must write the same file every time
     * @return the recipe
     */
    public static Recipe java(String name, String extension, List<Recipe> inputs, Maker maker) {
        return new Code(name, extension, inputs, maker);
    }

    /**
     * Returns a recipe for a hosted file, which is only read, never made.
     *
     * @param vector the name of the vector in {@code tools/testdata/vectors.tsv}
     * @return the recipe
     */
    public static Recipe hosted(String vector) {
        return new Hosted(vector, null);
    }

    /**
     * Returns a recipe for a member of a hosted archive.
     *
     * @param set the name of the set in {@code tools/testdata/archives.tsv}
     * @param member the path of the member
     * @return the recipe
     */
    public static Recipe hosted(String set, String member) {
        return new Hosted(set, member);
    }

    final String extension() {
        return extension;
    }

    final List<Recipe> inputs() {
        return inputs;
    }

    /** {@return the text that identifies how the file is made, without the versions of the tools and the inputs} */
    abstract String key();

    /** {@return the recipe, for a report} */
    @Override
    public String toString() {
        return inputs.isEmpty() ? key() : key() + " of " + inputs;
    }

    /** A run of an outside tool. */
    static final class Command extends Recipe {
        final Oracle.Tool tool;
        final List<String> arguments;

        private Command(Oracle.Tool tool, String extension, List<Recipe> inputs, List<String> arguments) {
            super(extension, inputs);
            if (!String.join("\n", arguments).contains("{out}")) {
                throw new IllegalArgumentException("the command names no {out}");
            }
            this.tool = tool;
            this.arguments = List.copyOf(arguments);
        }

        @Override
        String key() {
            return tool.executable() + " " + String.join(" ", arguments);
        }
    }

    /** A run of Java code. */
    static final class Code extends Recipe {
        final Maker maker;
        private final String name;

        private Code(String name, String extension, List<Recipe> inputs, Maker maker) {
            super(extension, inputs);
            this.name = name;
            this.maker = maker;
        }

        @Override
        String key() {
            return "java " + name;
        }
    }

    /** A hosted file. */
    static final class Hosted extends Recipe {
        final String name;
        final String member;

        private Hosted(String name, String member) {
            super("", List.of());
            this.name = name;
            this.member = member;
        }

        @Override
        String key() {
            return "hosted " + name + (member == null ? "" : " " + member);
        }
    }
}
