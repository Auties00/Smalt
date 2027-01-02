package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * What an outside tool finds in the first sound of a file, packet by packet.
 *
 * @param tool the tool, whose checksums only compare with its own
 * @param packets the checksum of the bytes of each packet, as the container holds them
 */
record Listing(Oracle.Tool tool, List<String> packets) {
    private static final Pattern PACKET = Pattern.compile("0x[0-9A-F]{8} \\d+");

    private static final Pattern DELAY = Pattern.compile("\\bdelay (-?\\d+) ");

    /** Lists the packets of a file by the first tool that reads it, or by a given one; empty where none does. */
    static Optional<Listing> of(CaseRun run, Path file, Oracle.Tool... tools) throws IOException {
        for (var tool : tools.length == 0 ? new Oracle.Tool[]{Oracle.Tool.FFPROBE, Oracle.Tool.GPAC} : tools) {
            List<String> packets;
            try {
                packets = tool == Oracle.Tool.FFPROBE ? ffprobe(run, file) : gpac(run, file, "inspect:deep:fmt=$crc$ $size$$lf$")
                        .filter(line -> PACKET.matcher(line).matches()).toList();
            } catch (IllegalStateException refused) {
                // GPAC has no reader for some containers
                continue;
            }
            if (!packets.isEmpty()) {
                return Optional.of(new Listing(tool, packets));
            }
        }
        return Optional.empty();
    }

    private static List<String> ffprobe(CaseRun run, Path file) throws IOException {
        // it refuses a movie whose sound has a rate that the table of AAC does not hold
        try {
            return new String(run.ask(Oracle.Tool.FFPROBE, "-v", "error", "-fflags", "+nofillin", "-select_streams", "a:0",
                    "-show_entries", "packet=data_hash", "-show_data_hash", "sha256", "-of", "csv=p=0", file.toString()).stdout(),
                    StandardCharsets.UTF_8).lines().filter(line -> !line.isBlank()).map(line -> line.replaceAll(",+$", ""))
                    .toList();
        } catch (IllegalStateException refused) {
            return List.of();
        }
    }

    /** {@return the packets that ffprobe lists of a file when it leaves its edits alone} */
    static List<String> unedited(CaseRun run, Path file) throws IOException {
        return new String(run.ask(Oracle.Tool.FFPROBE, "-v", "error", "-ignore_editlist", "1", "-fflags", "+nofillin", "-select_streams", "a:0",
                "-show_entries", "packet=data_hash", "-show_data_hash", "sha256", "-of", "csv=p=0", file.toString()).stdout(), StandardCharsets.UTF_8)
                .lines().filter(line -> !line.isBlank()).map(line -> line.replaceAll(",+$", "")).toList();
    }

    /** {@return the samples that a movie has its player leave out before the sound, by GPAC} */
    static int delay(CaseRun run, Path file) throws IOException {
        var matcher = gpac(run, file, "inspect:deep").map(DELAY::matcher).filter(java.util.regex.Matcher::find).findFirst();
        return matcher.map(found -> Math.max(0, -Integer.parseInt(found.group(1)))).orElse(0);
    }

    private static java.util.stream.Stream<String> gpac(CaseRun run, Path file, String filter) throws IOException {
        // a colon or a space in the path would end the name of the file
        var name = file.getFileName().toString();
        var plain = Files.createTempFile(Scratch.directory("hosted"), "gpac", name.substring(name.lastIndexOf('.')));
        try {
            Files.copy(file, plain, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            var result = run.ask(Oracle.Tool.GPAC, "-i", Path.of("").toAbsolutePath().relativize(plain.toAbsolutePath())
                    .toString().replace('\\', '/'), filter);
            return (new String(result.stdout(), StandardCharsets.UTF_8) + "\n" + result.stderr()).lines();
        } finally {
            Files.delete(plain);
        }
    }
}
