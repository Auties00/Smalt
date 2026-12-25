package com.github.auties00.smalt.capture.harness.sim;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.Opcode;
import java.lang.classfile.attribute.PermittedSubclassesAttribute;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Loads its own copy of Smalt's classes in which the calls that reach the machine go to the simulation: the clock,
 * the waits and the starts of threads to {@link VirtualTime}, the native linker to {@link SimLinker}. The code between
 * them is the product's, unchanged, so a scenario drives the real sessions of any operating system on any other.
 *
 * <p>Every loader is a world of its own: its classes share no static state with those of the test.
 */
public final class SimLoader extends ClassLoader {
    private static final String SMALT = "com.github.auties00.smalt.";

    private static final ClassDesc TIME = ClassDesc.of(VirtualTime.class.getName());

    private static final ClassDesc LINKER = ClassDesc.of(SimLinker.class.getName());

    /** The owners whose calls are replaced, each by the simulation class that declares the replacements. */
    private static final Map<String, ClassDesc> REPLACED = Map.ofEntries(
            Map.entry("java.lang.System", TIME),
            Map.entry("java.lang.Thread", TIME),
            Map.entry("java.lang.Thread$Builder", TIME),
            Map.entry("java.lang.Thread$Builder$OfPlatform", TIME),
            Map.entry("java.lang.Object", TIME),
            Map.entry("java.util.concurrent.locks.LockSupport", TIME),
            Map.entry("java.util.concurrent.locks.Condition", TIME),
            Map.entry("java.util.concurrent.CountDownLatch", TIME),
            Map.entry("java.lang.foreign.Linker", LINKER),
            Map.entry("java.lang.foreign.SymbolLookup", LINKER));

    private static final Set<String> REPLACEMENTS = replacements();

    private final ClassFile classFile;

    private SimLoader() {
        super("simulation", SimLoader.class.getClassLoader());
        classFile = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(
                ClassHierarchyResolver.ofResourceParsing(getParent()).orElse(ClassHierarchyResolver.defaultResolver())));
    }

    /**
     * Runs a scenario in a world of its own.
     *
     * @param scenario a class with a public constructor without arguments, loaded again in the new world
     * @param <T> the type of the result, of the JDK's classes only
     * @return what the scenario returns
     */
    public static <T> T run(Class<? extends Supplier<T>> scenario) throws Exception {
        return run(scenario, new Object[0]);
    }

    /**
     * Runs a scenario with arguments in a world of its own.
     *
     * @param scenario a class with one public constructor, loaded again in the new world
     * @param arguments the constructor's arguments, of the JDK's classes only
     * @param <T> the type of the result, of the JDK's classes only
     * @return what the scenario returns
     */
    @SuppressWarnings("unchecked")
    public static <T> T run(Class<? extends Supplier<T>> scenario, Object... arguments) throws Exception {
        var loader = new SimLoader();
        var time = loader.loadClass(VirtualTime.class.getName());
        try {
            var type = loader.loadClass(scenario.getName());
            var supplier = (Supplier<T>) type.getConstructors()[0].newInstance(arguments);
            var result = supplier.get();
            loader.loadClass(SimLinker.class.getName()).getMethod("requireNoFailure").invoke(null);
            return result;
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception exception) {
                throw exception;
            }
            throw (Error) failure.getCause();
        } finally {
            time.getMethod("shutdown").invoke(null);
        }
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (!name.startsWith(SMALT)) {
            return super.loadClass(name, resolve);
        }
        synchronized (getClassLoadingLock(name)) {
            var loaded = findLoadedClass(name);
            if (loaded == null) {
                var bytes = read(name);
                loaded = defineClass(name, name.startsWith(SimLoader.class.getPackageName() + ".") ? bytes
                        : rewrite(bytes), 0);
            }
            return loaded;
        }
    }

    private Class<?> defineClass(String name, byte[] bytes, int offset) {
        return defineClass(name, bytes, offset, bytes.length);
    }

    private byte[] read(String name) throws ClassNotFoundException {
        try (var in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
            if (in == null) {
                throw new ClassNotFoundException(name);
            }
            return in.readAllBytes();
        } catch (IOException failure) {
            throw new ClassNotFoundException(name, failure);
        }
    }

    private byte[] rewrite(byte[] bytes) {
        var model = classFile.parse(bytes);
        // a simulated implementation of a sealed interface is not among its permitted ones
        var open = ClassTransform.dropping(element -> element instanceof PermittedSubclassesAttribute);
        return classFile.transformClass(model, open.andThen(ClassTransform.transformingMethodBodies(SimLoader::redirect)));
    }

    private static void redirect(CodeBuilder code, CodeElement element) {
        switch (element) {
            case InvokeInstruction call -> {
                var target = replacement(call.owner().asSymbol(), call.name().stringValue(), call.typeSymbol(),
                        call.opcode() == Opcode.INVOKESTATIC);
                if (target == null || call.opcode() == Opcode.INVOKESPECIAL) {
                    code.with(element);
                } else {
                    code.invokestatic(target.owner(), target.name(), target.type());
                }
            }
            case InvokeDynamicInstruction site -> code.invokedynamic(DynamicCallSiteDesc.of(site.bootstrapMethod(),
                    site.name().stringValue(), site.typeSymbol(), site.bootstrapArgs().stream().map(SimLoader::redirect)
                            .toArray(ConstantDesc[]::new)));
            default -> code.with(element);
        }
    }

    /** Redirects a method reference such as {@code System::nanoTime}. */
    private static ConstantDesc redirect(ConstantDesc argument) {
        if (!(argument instanceof DirectMethodHandleDesc handle)) {
            return argument;
        }
        var isStatic = handle.kind() == DirectMethodHandleDesc.Kind.STATIC
                       || handle.kind() == DirectMethodHandleDesc.Kind.INTERFACE_STATIC;
        if (!isStatic && handle.kind() != DirectMethodHandleDesc.Kind.VIRTUAL
            && handle.kind() != DirectMethodHandleDesc.Kind.INTERFACE_VIRTUAL) {
            return argument;
        }
        var target = replacement(handle.owner(), handle.methodName(), MethodTypeDesc.ofDescriptor(
                handle.lookupDescriptor()), isStatic);
        return target == null ? argument : MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC,
                target.owner(), target.name(), target.type());
    }

    private record Target(ClassDesc owner, String name, MethodTypeDesc type) {
    }

    /** Returns the replacement of a call, whose first argument is the receiver of a method that has one. */
    private static Target replacement(ClassDesc owner, String name, MethodTypeDesc type, boolean isStatic) {
        if (owner.isArray()) {
            return null;
        }
        var simulation = REPLACED.get(owner.packageName().isEmpty() ? owner.displayName()
                : owner.packageName() + "." + owner.descriptorString()
                .substring(owner.descriptorString().lastIndexOf('/') + 1, owner.descriptorString().length() - 1));
        if (simulation == null) {
            return null;
        }
        // Builder.OfPlatform declares its own start and unstarted nowhere: the receiver is the interface that does
        var receiver = owner.equals(ClassDesc.of("java.lang.Thread$Builder$OfPlatform"))
                ? ClassDesc.of("java.lang.Thread$Builder") : owner;
        var full = isStatic ? type : type.insertParameterTypes(0, receiver);
        return REPLACEMENTS.contains(name + full.descriptorString()) ? new Target(simulation, name, full) : null;
    }

    private static Set<String> replacements() {
        var found = new HashSet<String>();
        for (var type : Set.of(VirtualTime.class, SimLinker.class)) {
            Arrays.stream(type.getMethods()).filter(method -> method.isAnnotationPresent(Replaces.class))
                    .forEach(method -> found.add(method.getName() + MethodTypeDesc.of(
                            method.getReturnType().describeConstable().orElseThrow(),
                            Arrays.stream(method.getParameterTypes()).map(parameter -> parameter.describeConstable()
                                    .orElseThrow()).toList()).descriptorString()));
        }
        return Set.copyOf(found);
    }
}
