package com.github.auties00.smalt;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.InnerClassInfo;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the built artifacts to the exception model, read from their class files: the throwable types Smalt declares,
 * their shape and place, and the clauses of the exported API that the compiler alone does not keep in shape.
 *
 * <p>The artifacts are the Smalt jars and class directories of the test class path and of the
 * {@code smalt.it.classFiles} system property (every published artifact, the test kit and the test classes left
 * out): the build passes {@code smalt-desktop} and {@code smalt-aot} through the property, since it keeps them off
 * the test class path. Exported means public or protected, in public or protected types, of a package its module
 * exports to every module.
 */
@DisplayName("Exception model")
class ExceptionModelTest {
    private static final String THROWABLE = "java/lang/Throwable";
    private static final String MEDIA = "com/github/auties00/smalt/exception/MediaException";
    private static final String CAPTURE = "com/github/auties00/smalt/capture/exception/CaptureException";
    private static final Set<String> ARTIFACTS = Set.of("core", "image", "audio", "video", "mpeg", "capture",
            "desktop", "aot");

    /** Every class of the artifacts, by internal name. */
    private static final Map<String, ClassModel> CLASSES = new HashMap<>();

    /** The packages the artifacts export to every module, as internal names. */
    private static final Set<String> EXPORTED = new HashSet<>();

    /** The artifacts that were read, by artifact name. */
    private static final Set<String> READ = new TreeSet<>();

    @BeforeAll
    static void read() throws IOException {
        var entries = new ArrayList<String>(List.of(System.getProperty("java.class.path").split(File.pathSeparator)));
        entries.addAll(List.of(System.getProperty("smalt.it.classFiles", "").split(File.pathSeparator)));
        for (var entry : entries) {
            if (entry.isBlank()) {
                continue;
            }
            var path = Path.of(entry);
            var artifact = artifact(path);
            if (artifact == null) {
                continue;
            }
            READ.add(artifact);
            if (Files.isDirectory(path)) {
                read(path);
            } else {
                try (var jar = FileSystems.newFileSystem(path)) {
                    read(jar.getPath("/"));
                }
            }
        }
    }

    /**
     * Returns the artifact a class path entry holds the main classes of, or {@code null} for any other entry: a
     * {@code smalt-<artifact>-<version>.jar} other than a test jar, or the {@code <artifact>/target/classes}
     * directory of a reactor build.
     */
    private static String artifact(Path path) {
        var name = path.getFileName() == null ? "" : path.getFileName().toString();
        if (name.startsWith("smalt-") && name.endsWith(".jar") && !name.endsWith("-tests.jar")) {
            var artifact = name.substring("smalt-".length(), name.indexOf('-', "smalt-".length()));
            return ARTIFACTS.contains(artifact) ? artifact : null;
        }
        if (name.equals("classes") && path.getParent() != null && path.getParent().getParent() != null
                && path.getParent().getFileName().toString().equals("target")) {
            var artifact = path.getParent().getParent().getFileName().toString();
            return ARTIFACTS.contains(artifact) ? artifact : null;
        }
        return null;
    }

    private static void read(Path root) throws IOException {
        List<Path> files;
        try (Stream<Path> paths = Files.walk(root)) {
            files = paths.filter(path -> path.toString().endsWith(".class")).sorted().toList();
        }
        for (var file : files) {
            var model = ClassFile.of().parse(Files.readAllBytes(file));
            if (file.getFileName().toString().equals("module-info.class")) {
                model.findAttribute(Attributes.module()).ifPresent(module -> module.exports().forEach(exports -> {
                    if (exports.exportsTo().isEmpty()) {
                        EXPORTED.add(exports.exportedPackage().name().stringValue());
                    }
                }));
            } else {
                CLASSES.put(model.thisClass().asInternalName(), model);
            }
        }
    }

    @Test
    @DisplayName("every artifact was read")
    void everyArtifact() {
        assertEquals(ARTIFACTS, READ, "the artifacts on the test class path and in smalt.it.classFiles");
        assertTrue(CLASSES.containsKey(MEDIA) && CLASSES.containsKey(CAPTURE), "the two families were read");
    }

    @Test
    @DisplayName("public throwables of exported packages are in an exception package")
    void exceptionPackages() {
        var misplaced = new TreeSet<String>();
        for (var name : throwables()) {
            if (exportedType(name) && !packageOf(name).endsWith("/exception")) {
                misplaced.add(name);
            }
        }
        assertEquals(Set.of(), misplaced, "public throwables outside an exception package");
    }

    @Test
    @DisplayName("a throwable with subclasses is abstract and sealed, any other is final")
    void sealedOrFinal() {
        var parents = new HashSet<String>();
        for (var name : throwables()) {
            CLASSES.get(name).superclass().ifPresent(superclass -> parents.add(superclass.asInternalName()));
        }
        var wrong = new TreeSet<String>();
        for (var name : throwables()) {
            var model = CLASSES.get(name);
            var flags = model.flags();
            var sealed = model.findAttribute(Attributes.permittedSubclasses()).isPresent();
            var ok = parents.contains(name)
                    ? flags.has(AccessFlag.ABSTRACT) && sealed
                    : flags.has(AccessFlag.FINAL) && !sealed;
            if (!ok) {
                wrong.add(name);
            }
        }
        assertEquals(Set.of(), wrong, "throwables neither abstract and sealed with subclasses nor final without");
    }

    @Test
    @DisplayName("no throwable extends RuntimeException or Error")
    void checked() throws ClassNotFoundException {
        var unchecked = new TreeSet<String>();
        for (var name : throwables()) {
            var jdk = jdkAncestor(name);
            if (RuntimeException.class.isAssignableFrom(jdk) || Error.class.isAssignableFrom(jdk)) {
                unchecked.add(name + " extends " + jdk.getName());
            }
        }
        assertEquals(Set.of(), unchecked, "unchecked throwables");
    }

    @Test
    @DisplayName("the media and capture families have the approved shape")
    void families() {
        assertEquals(Set.of("Malformed", "Unsupported", "MissingKey", "LimitExceeded", "CapacityExceeded",
                "TargetUnreachable"), permitted(MEDIA), "the cases of MediaException");
        assertEquals(Set.of("MissingProvider", "Feature"), permitted(MEDIA + "$Unsupported"),
                "the cases of MediaException.Unsupported");
        assertEquals(Set.of("DeviceUnavailable", "DeviceBusy", "AccessDenied", "Unsupported", "DeviceFailure"),
                permitted(CAPTURE), "the cases of CaptureException");
        assertEquals("java/lang/Exception", CLASSES.get(MEDIA).superclass().orElseThrow().asInternalName());
        assertEquals("java/lang/Exception", CLASSES.get(CAPTURE).superclass().orElseThrow().asInternalName());
        var publicTypes = new TreeSet<String>();
        for (var name : throwables()) {
            if (exportedType(name)) {
                publicTypes.add(name.substring(name.lastIndexOf('/') + 1));
            }
        }
        assertEquals(new TreeSet<>(Set.of("MediaException", "MediaException$Malformed", "MediaException$Unsupported",
                        "MediaException$Unsupported$MissingProvider", "MediaException$Unsupported$Feature",
                        "MediaException$MissingKey", "MediaException$LimitExceeded",
                        "MediaException$CapacityExceeded", "MediaException$TargetUnreachable",
                        "MemoryBudgetExceededException", "CaptureException", "CaptureException$DeviceUnavailable",
                        "CaptureException$DeviceBusy", "CaptureException$AccessDenied", "CaptureException$Unsupported",
                        "CaptureException$DeviceFailure")),
                publicTypes, "the public throwables");
    }

    @Test
    @DisplayName("no exported method declares Exception or Throwable, except where it runs the application's code")
    void noBroadClauses() {
        // a training round and workload run the application's own code, and the training launcher rethrows what the
        // application's main method throws
        var allowed = Set.of("com/github/auties00/smalt/aot/TrainingRound.run",
                "com/github/auties00/smalt/aot/TrainingWorkload.round", "com/github/auties00/smalt/aot/SmaltTraining.main");
        var broad = new TreeSet<String>();
        for (var method : exportedMethods()) {
            for (var thrown : thrown(method)) {
                if ((thrown.equals("java/lang/Exception") || thrown.equals(THROWABLE))
                        && !allowed.contains(key(method))) {
                    broad.add(key(method) + " throws " + thrown);
                }
            }
        }
        assertEquals(Set.of(), broad, "exported methods with a broad clause");
    }

    @Test
    @DisplayName("exported methods name the categories of MediaException, never the leaves of Unsupported")
    void categories() {
        var leaves = new TreeSet<String>();
        for (var method : exportedMethods()) {
            for (var thrown : thrown(method)) {
                if (thrown.startsWith(MEDIA + "$Unsupported$")) {
                    leaves.add(key(method) + " throws " + thrown);
                }
            }
        }
        assertEquals(Set.of(), leaves, "exported methods declaring a leaf of Unsupported");
    }

    @Test
    @DisplayName("codecs take no callback")
    void noCallbacks() {
        var codecs = Set.of("com/github/auties00/smalt/audio/AudioDecoder", "com/github/auties00/smalt/audio/AudioEncoder",
                "com/github/auties00/smalt/video/VideoDecoder", "com/github/auties00/smalt/video/VideoEncoder");
        var callbacks = new TreeSet<String>();
        for (var entry : CLASSES.entrySet()) {
            if (codecs.stream().noneMatch(codec -> implementsType(entry.getKey(), codec))) {
                continue;
            }
            for (var method : entry.getValue().methods()) {
                if (!method.flags().has(AccessFlag.PUBLIC) && !method.flags().has(AccessFlag.PROTECTED)) {
                    continue;
                }
                for (var parameter : method.methodTypeSymbol().parameterList()) {
                    if (parameter.packageName().equals("java.util.function")) {
                        callbacks.add(key(method) + "(" + parameter.displayName() + ")");
                    }
                }
            }
        }
        assertEquals(Set.of(), callbacks, "codec methods taking a java.util.function callback");
    }

    @Test
    @DisplayName("in-memory entry points declare InterruptedException and never IOException")
    void inMemory() {
        var memory = ClassDesc.of("com.github.auties00.smalt.io.MemoryMediaSource");
        var bytes = ClassDesc.ofDescriptor("[B");
        var transport = Set.of("com.github.auties00.smalt.io.MediaSource", "com.github.auties00.smalt.io.MediaSink",
                "java.nio.file.Path", "java.net.URI", "java.io.InputStream", "java.io.OutputStream",
                "java.nio.channels.SeekableByteChannel");
        // sniffers read a bounded prefix and never compute, so they cannot run long enough to be interrupted, and the
        // factories of the sources in memory read nothing
        var sniffers = Set.of("com/github/auties00/smalt/container/Containers.detect",
                "com/github/auties00/smalt/container/Containers.detectName",
                "com/github/auties00/smalt/image/Images.detect", "com/github/auties00/smalt/io/MediaSource.of");
        var io = new TreeSet<String>();
        var uninterruptible = new TreeSet<String>();
        for (var method : exportedMethods()) {
            var parameters = method.methodTypeSymbol().parameterList();
            var static_ = method.flags().has(AccessFlag.STATIC);
            var inMemory = parameters.contains(memory) || static_ && !parameters.isEmpty()
                    && parameters.getFirst().equals(bytes);
            if (!inMemory || parameters.stream().anyMatch(parameter -> transport.contains(name(parameter)))
                    || !static_ && receiverDoesTransport(method)) {
                continue;
            }
            var thrown = thrown(method);
            var signature = key(method) + method.methodTypeSymbol().displayDescriptor();
            if (thrown.contains("java/io/IOException")) {
                io.add(signature);
            }
            // an in-memory entry point is the memory form of an operation that also takes a transport
            if (hasTransportForm(method, transport) && !sniffers.contains(key(method))
                    && !thrown.contains("java/lang/InterruptedException")) {
                uninterruptible.add(signature);
            }
        }
        assertEquals(Set.of(), io, "in-memory entry points declaring IOException");
        assertEquals(Set.of(), uninterruptible, "in-memory entry points not declaring InterruptedException");
    }

    @Test
    @DisplayName("codec calls declare InterruptedException")
    void interruptibleCodecs() {
        var codecs = Set.of("com/github/auties00/smalt/audio/AudioDecoder", "com/github/auties00/smalt/audio/AudioEncoder",
                "com/github/auties00/smalt/video/VideoDecoder", "com/github/auties00/smalt/video/VideoEncoder");
        var wrong = new TreeSet<String>();
        for (var method : exportedMethods()) {
            if (method.flags().has(AccessFlag.STATIC)) {
                continue;
            }
            var owner = method.parent().orElseThrow().thisClass().asInternalName();
            if (codecs.stream().noneMatch(codec -> implementsType(owner, codec))) {
                continue;
            }
            var name = method.methodName().stringValue();
            if (codecCall(name) && !thrown(method).contains("java/lang/InterruptedException")) {
                wrong.add(key(method) + method.methodTypeSymbol().displayDescriptor());
            }
        }
        assertEquals(Set.of(), wrong, "codec calls not declaring InterruptedException");
    }

    @Test
    @DisplayName("the construction of a codec declares no InterruptedException")
    void uninterruptibleConstruction() {
        var codecs = Set.of("com/github/auties00/smalt/audio/AudioDecoder", "com/github/auties00/smalt/audio/AudioEncoder",
                "com/github/auties00/smalt/video/VideoDecoder", "com/github/auties00/smalt/video/VideoEncoder");
        var constructions = 0;
        var wrong = new TreeSet<String>();
        for (var method : exportedMethods()) {
            var type = method.methodName().equalsString("<init>") ? method.parent().orElseThrow().thisClass().asSymbol()
                    : method.methodTypeSymbol().returnType();
            if (!type.isClassOrInterface()) {
                continue;
            }
            var descriptor = type.descriptorString();
            var made = descriptor.substring(1, descriptor.length() - 1);
            if (codecs.stream().noneMatch(codec -> implementsType(made, codec))) {
                continue;
            }
            constructions++;
            if (thrown(method).contains("java/lang/InterruptedException")) {
                wrong.add(key(method) + method.methodTypeSymbol().displayDescriptor());
            }
        }
        assertTrue(constructions > 30, constructions + " constructors and factories of codecs");
        assertEquals(Set.of(), wrong, "constructors and factories of codecs declaring InterruptedException");
    }

    /**
     * Returns whether a method name is that of a call that codes: {@code decode}, {@code encode}, {@code poll},
     * {@code finish}, {@code conceal} and {@code recover} and their forms ({@code pollIntegers},
     * {@code decodeTolerant}, {@code encodeFrame}, {@code finishTolerant}), but not the accessors that merely
     * start like them ({@code encodes}, {@code decodesRegions}).
     */
    private static boolean codecCall(String name) {
        for (var verb : List.of("decode", "encode", "poll", "finish", "conceal", "recover")) {
            if (name.equals(verb) || name.startsWith(verb) && Character.isUpperCase(name.charAt(verb.length()))) {
                return true;
            }
        }
        return false;
    }

    /** Returns whether the class of a method has a method of the same name that takes a transport parameter. */
    private static boolean hasTransportForm(MethodModel method, Set<String> transport) {
        var owner = method.parent().orElseThrow();
        for (var other : owner.methods()) {
            if (other != method && other.methodName().equals(method.methodName())
                    && other.methodTypeSymbol().parameterList().stream()
                    .anyMatch(parameter -> transport.contains(name(parameter)))) {
                return true;
            }
        }
        return false;
    }

    /** Returns whether an instance method belongs to a source, sink, reader or writer that does I/O itself. */
    private static boolean receiverDoesTransport(MethodModel method) {
        var owner = method.parent().orElseThrow().thisClass().asInternalName();
        return implementsType(owner, "com/github/auties00/smalt/io/MediaSource")
                || implementsType(owner, "com/github/auties00/smalt/io/MediaSink");
    }

    private static String name(ClassDesc type) {
        return type.isClassOrInterface() ? type.packageName() + "." + type.displayName() : type.descriptorString();
    }

    /** Returns the throwables the artifacts declare. */
    private static List<String> throwables() {
        var found = new ArrayList<String>();
        for (var name : CLASSES.keySet()) {
            if (jdkAncestorName(name) != null && isThrowable(name)) {
                found.add(name);
            }
        }
        return found;
    }

    private static boolean isThrowable(String name) {
        try {
            return Throwable.class.isAssignableFrom(jdkAncestor(name));
        } catch (ClassNotFoundException exception) {
            return false;
        }
    }

    /** Returns the first superclass of a Smalt class that is not one of the artifacts' classes. */
    private static Class<?> jdkAncestor(String name) throws ClassNotFoundException {
        return Class.forName(jdkAncestorName(name).replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
    }

    private static String jdkAncestorName(String name) {
        var current = name;
        while (CLASSES.containsKey(current)) {
            var superclass = CLASSES.get(current).superclass();
            if (superclass.isEmpty()) {
                return null;
            }
            current = superclass.get().asInternalName();
        }
        return current;
    }

    /** Returns whether a class is, extends or implements a type, through the artifacts' classes. */
    private static boolean implementsType(String name, String type) {
        if (name.equals(type)) {
            return true;
        }
        var model = CLASSES.get(name);
        if (model == null) {
            return false;
        }
        if (model.superclass().isPresent() && implementsType(model.superclass().get().asInternalName(), type)) {
            return true;
        }
        for (var implemented : model.interfaces()) {
            if (implementsType(implemented.asInternalName(), type)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> permitted(String name) {
        var simple = new HashSet<String>();
        CLASSES.get(name).findAttribute(Attributes.permittedSubclasses()).orElseThrow().permittedSubclasses()
                .forEach(entry -> {
                    var permitted = entry.asInternalName();
                    simple.add(permitted.substring(permitted.lastIndexOf('$') + 1));
                });
        return simple;
    }

    /** Returns the public and protected methods and constructors of the exported types. */
    private static List<MethodModel> exportedMethods() {
        var methods = new ArrayList<MethodModel>();
        for (var entry : CLASSES.entrySet()) {
            if (!exportedType(entry.getKey())) {
                continue;
            }
            for (var method : entry.getValue().methods()) {
                var flags = method.flags();
                if ((flags.has(AccessFlag.PUBLIC) || flags.has(AccessFlag.PROTECTED))
                        && !flags.has(AccessFlag.SYNTHETIC) && !flags.has(AccessFlag.BRIDGE)) {
                    methods.add(method);
                }
            }
        }
        return methods;
    }

    /** Returns whether a type is public or protected, and so are the types it is nested in, in an exported package. */
    private static boolean exportedType(String name) {
        if (!EXPORTED.contains(packageOf(name))) {
            return false;
        }
        var model = CLASSES.get(name);
        if (model == null) {
            return false;
        }
        var nested = model.findAttribute(Attributes.innerClasses()).stream()
                .flatMap(attribute -> attribute.classes().stream())
                .filter(info -> info.innerClass().asInternalName().equals(name))
                .findFirst();
        if (nested.isEmpty()) {
            return model.flags().has(AccessFlag.PUBLIC);
        }
        InnerClassInfo info = nested.get();
        var flags = info.flags();
        if (!flags.contains(AccessFlag.PUBLIC) && !flags.contains(AccessFlag.PROTECTED)) {
            return false;
        }
        return info.outerClass().map(outer -> exportedType(outer.asInternalName())).orElse(false);
    }

    private static String packageOf(String name) {
        var slash = name.lastIndexOf('/');
        return slash < 0 ? "" : name.substring(0, slash);
    }

    private static List<String> thrown(MethodModel method) {
        return method.findAttribute(Attributes.exceptions())
                .map(attribute -> attribute.exceptions().stream().map(entry -> entry.asInternalName()).toList())
                .orElse(List.of());
    }

    private static String key(MethodModel method) {
        return method.parent().orElseThrow().thisClass().asInternalName() + "." + method.methodName().stringValue();
    }
}
