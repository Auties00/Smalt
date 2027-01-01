package com.github.auties00.smalt.aot.harness;

import com.github.auties00.smalt.aot.TrainingFamily;
import com.github.auties00.smalt.aot.internal.Workloads;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.File;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LineNumber;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Every workload of Smalt's really produces something. The workloads hand their results to {@code Blackhole}; a copy of
 * it whose method also notes who called it and with what, and copies of the workloads that note their calls into Smalt,
 * stand before the real ones on the class path of a JVM of its own.
 */
@Tag("harness")
@Tag("harness-training")
@DisplayName("Every training workload produces output")
class WorkloadOutputTest {
    private static final String INTERNAL = "com/github/auties00/smalt/aot/internal/";

    /**
     * Some of the workloads of a family, that one JVM runs.
     *
     * @param family the family
     * @param part which of its parts, from zero
     * @param parts into how many it is divided
     */
    private record Group(TrainingFamily family, int part, int parts) {
        private static List<Group> of(TrainingFamily family) {
            // the setups of the MPEG family encode for a quarter of an hour, so each workload is a case of its own
            var parts = family == TrainingFamily.MPEG ? Workloads.of(family).size() : 1;
            return IntStream.range(0, parts).mapToObj(part -> new Group(family, part, parts)).toList();
        }

        private String id() {
            return family.name().toLowerCase(Locale.ROOT) + (parts > 1 ? "-"
                    + Workloads.of(family).get(part).name() : "");
        }
    }

    private static String hash;

    @TestFactory
    @DisplayName("each workload hands over results, and every place that hands one over is reached")
    Stream<DynamicTest> outputs() throws Exception {
        var groups = Stream.of(TrainingFamily.values()).flatMap(family -> Group.of(family).stream()).toList();
        var cases = new ArrayList<Case<List<Group>>>();
        for (var group : groups) {
            cases.add(new Case<>("workloads", group.id(), List.of(group)));
        }
        cases.add(new Case<>("workloads", "every-place", groups));
        return Check.of(WorkloadOutputTest.class).cases("output", cases, (judged, run) -> {
            run.measure("judge", "the calls of Blackhole.consume");
            if (judged.size() == 1) {
                judge(results(judged.getFirst()), run);
            } else {
                judgePlaces(judged, run);
            }
        });
    }

    private static void judge(Map<?, ?> results, CaseRun run) {
        run.measure("workloads", results.size());
        var idle = new ArrayList<String>();
        var empty = new ArrayList<String>();
        var effortless = new ArrayList<String>();
        var unended = new ArrayList<String>();
        for (var entry : results.entrySet()) {
            var failure = Json.at(entry.getValue(), "failure");
            run.expect("runs", failure == null, entry.getKey() + " failed: " + failure);
            var places = (Map<?, ?>) Json.at(entry.getValue(), "places");
            if (places.isEmpty()) {
                idle.add(entry.getKey().toString());
            }
            Json.list(entry.getValue(), "idle").forEach(place -> effortless.add(entry.getKey() + " at " + place));
            Json.list(entry.getValue(), "unended").forEach(method -> unended.add(entry.getKey() + " in " + method));
            for (var place : places.entrySet()) {
                if (((Json.Num) place.getValue()).value() == 0) {
                    empty.add(entry.getKey() + " at " + place.getKey());
                }
            }
        }
        run.expect("produces", !results.isEmpty() && idle.isEmpty(), "workloads that hand over nothing: " + idle);
        run.expect("works", effortless.isEmpty(), "results handed over without a call into Smalt since the last one: "
                + effortless);
        run.expect("to-the-end", unended.isEmpty(), "workloads that read packets or pictures and never come to the end"
                + ": " + unended);
        run.expect("not-empty", empty.isEmpty(), "results that are always zero: " + empty);
    }

    /** Families share helpers, so a place is missed when no family reaches it. */
    private static void judgePlaces(List<Group> groups, CaseRun run) throws Exception {
        var missed = new TreeSet<>(places());
        run.measure("places", missed.size());
        for (var group : groups) {
            for (var result : results(group).values()) {
                ((Map<?, ?>) Json.at(result, "places")).keySet().forEach(place -> missed.remove(place.toString()));
            }
        }
        run.expect("reached", missed.isEmpty(), "places that hand over a result and were never reached: " + missed);
    }

    /**
     * Returns what each workload handed over: name to {@code failure} and {@code places}. It is kept for the same
     * classes, for the case of every place, which may run in another JVM.
     */
    private static synchronized Map<?, ?> results(Group group) throws Exception {
        var kept = Scratch.directory("harness-blackhole").resolve("results-" + classesHash() + "-" + group.id()
                + ".json");
        if (!Files.isRegularFile(kept)) {
            var child = Child.run(Map.of(), instrumented() + File.pathSeparator + System.getProperty("java.class.path"),
                    List.of("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED"),
                    Produced.class.getName(), group.family().name(), Integer.toString(group.part()),
                    Integer.toString(group.parts()));
            var results = (Map<?, ?>) Json.parse(child.result());
            // a failure may be of the machine, not of the classes
            if (results.values().stream().anyMatch(result -> Json.at(result, "failure") != null)) {
                return results;
            }
            Scratch.share(kept, child.result().getBytes(StandardCharsets.UTF_8));
        }
        return (Map<?, ?>) Json.parse(Files.readString(kept));
    }

    /** Returns a hash of the names, sizes and dates of all classes the workloads may run. */
    private static String classesHash() throws Exception {
        if (hash == null) {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
                if (Files.notExists(Path.of(entry))) {
                    continue;
                }
                try (var files = Files.find(Path.of(entry), Integer.MAX_VALUE, (file, attributes) -> {
                    if (attributes.isRegularFile()) {
                        digest.update((file + " " + attributes.size() + " " + attributes.lastModifiedTime())
                                .getBytes(StandardCharsets.UTF_8));
                    }
                    return false;
                })) {
                    files.forEach(file -> {});
                }
            }
            hash = HexFormat.of().formatHex(digest.digest(), 0, 8);
        }
        return hash;
    }

    /** Returns the lines of the workload classes that call {@code Blackhole.consume}. */
    private static List<String> places() throws IOException {
        var places = new ArrayList<String>();
        try (var files = Files.list(classes().resolve(INTERNAL))) {
            for (var file : files.filter(file -> file.toString().endsWith(".class")).toList()) {
                var type = file.getFileName().toString().replace(".class", "");
                for (var method : ClassFile.of().parse(file).methods()) {
                    var line = 0;
                    for (var element : method.code().map(code -> code.elementList()).orElse(List.of())) {
                        if (element instanceof LineNumber number) {
                            line = number.line();
                        } else if (element instanceof InvokeInstruction call
                                && call.owner().asInternalName().equals(INTERNAL + "Blackhole")
                                && call.name().equalsString("consume")) {
                            places.add(type + ":" + line);
                        }
                    }
                }
            }
        }
        return places;
    }

    private static Path classes() throws IOException {
        for (var entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (Files.isRegularFile(Path.of(entry, INTERNAL + "Blackhole.class"))) {
                return Path.of(entry);
            }
        }
        throw new IOException("the classes of smalt-aot are not in a directory of the class path");
    }

    /** Returns a class of the workloads that also notes its calls into the rest of Smalt and what readers answer. */
    private static byte[] watched(Path file) throws IOException {
        var notes = ClassDesc.of(Produced.class.getName());
        var classFile = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(
                ClassHierarchyResolver.ofClassLoading(WorkloadOutputTest.class.getClassLoader())));
        return classFile.transformClass(classFile.parse(file), ClassTransform.transformingMethodBodies((code,
                element) -> {
            var call = element instanceof InvokeInstruction invoke ? invoke : null;
            var owner = call == null ? "" : call.owner().asInternalName();
            var smalt = owner.startsWith("com/github/auties00/smalt/")
                    && !owner.startsWith("com/github/auties00/smalt/aot/");
            if (smalt) {
                code.invokestatic(notes, "called", MethodTypeDesc.ofDescriptor("()V"));
            }
            code.with(element);
            if (smalt && call.name().equalsString("read") && call.typeSymbol().parameterCount() == 0
                    && !call.typeSymbol().returnType().isPrimitive()) {
                code.dup().invokestatic(notes, "read", MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;)V"));
            }
        }));
    }

    /** Writes the changed {@code Blackhole} and workloads and returns the directory of them. */
    private static Path instrumented() throws IOException {
        var parsed = ClassFile.of().parse(classes().resolve(INTERNAL + "Blackhole.class"));
        var hook = new CodeTransform() {
            @Override
            public void atStart(CodeBuilder code) {
                code.lload(0).invokestatic(ClassDesc.of(Produced.class.getName()), "record",
                        MethodTypeDesc.ofDescriptor("(J)V"));
            }

            @Override
            public void accept(CodeBuilder code, CodeElement element) {
                code.with(element);
            }
        };
        var changed = ClassFile.of().transformClass(parsed, ClassTransform.transformingMethodBodies(
                method -> method.methodName().equalsString("consume"), hook));
        var directory = Scratch.directory("harness-blackhole");
        Scratch.share(directory.resolve(INTERNAL + "Blackhole.class"), changed);
        try (var files = Files.list(classes().resolve(INTERNAL))) {
            for (var file : files.filter(file -> file.toString().endsWith(".class")
                    && !file.endsWith("Blackhole.class")).toList()) {
                Scratch.share(directory.resolve(INTERNAL + file.getFileName()), watched(file));
            }
        }
        return directory.toAbsolutePath();
    }
}
