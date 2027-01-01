package com.github.auties00.smalt.capture.harness.sim;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.GroupLayout;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The native linker of a simulated world: its functions are Java methods, found by name in simulated libraries or
 * by the address a simulated object holds, and an upcall stub is an address the simulation calls through
 * {@link #call}. A function nothing defined fails the scenario with its name once it is called.
 */
public final class SimLinker {
    /** A simulated native function. */
    @FunctionalInterface
    public interface Function {
        /**
         * Runs the function.
         *
         * @param arguments the arguments, as the function descriptor carries them
         * @return the result, or {@code null} for none
         */
        Object call(Object... arguments) throws Throwable;
    }

    private static final Map<Long, Function> FUNCTIONS = new ConcurrentHashMap<>();

    private static final Map<String, MemorySegment> SYMBOLS = new HashMap<>();

    /** The errno a call of a function reports, where its handle captures it. */
    private static volatile int errno;

    private static volatile Throwable failure;

    private static final MethodHandle DISPATCH;

    static {
        try {
            DISPATCH = MethodHandles.lookup().findStatic(SimLinker.class, "dispatch", MethodType.methodType(Object.class,
                    MemorySegment.class, boolean.class, boolean.class, Object[].class));
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private SimLinker() {
        throw new AssertionError();
    }

    /**
     * Defines a function of the simulated libraries.
     *
     * @param name its symbol
     * @param function what it does
     */
    public static synchronized void define(String name, Function function) {
        SYMBOLS.put(name, pointer(function));
    }

    /**
     * Returns a new function pointer.
     *
     * @param function what it does
     * @return its address
     */
    public static MemorySegment pointer(Function function) {
        var address = Arena.global().allocate(8);
        FUNCTIONS.put(address.address(), function);
        return address;
    }

    /**
     * Calls a function pointer, such as a callback the product registered.
     *
     * @param pointer the pointer
     * @param arguments the arguments
     * @return the result
     */
    public static Object call(MemorySegment pointer, Object... arguments) {
        var function = FUNCTIONS.get(pointer.address());
        if (function == null) {
            throw new IllegalStateException("no function at " + pointer);
        }
        try {
            return function.call(arguments);
        } catch (Throwable thrown) {
            throw fail(thrown);
        }
    }

    /**
     * Sets the errno of the call under way.
     *
     * @param code the code
     */
    public static void errno(int code) {
        errno = code;
    }

    /** Records what the product must not hide from the scenario, such as a call the simulation does not know. */
    static RuntimeException fail(Throwable thrown) {
        if (failure == null) {
            failure = thrown;
        }
        return new IllegalStateException("the simulation failed", thrown);
    }

    /** Fails when a simulated function, or a thread of the product, failed. */
    public static void requireNoFailure() {
        if (failure != null) {
            throw new IllegalStateException("the simulation failed", failure);
        }
    }

    private static Object dispatch(MemorySegment target, boolean returnsStruct, boolean capturesErrno, Object[] arguments) {
        var address = target;
        var first = 0;
        if (address == null) {
            address = (MemorySegment) arguments[0];
            first = 1;
        }
        Object allocator = null;
        if (returnsStruct) {
            allocator = arguments[first++];
        }
        MemorySegment state = null;
        if (capturesErrno) {
            state = (MemorySegment) arguments[first];
            first++;
        }
        // a function that returns a structure gets the allocator to make it with as its first argument
        var passed = new Object[arguments.length - first + (returnsStruct ? 1 : 0)];
        System.arraycopy(arguments, first, passed, returnsStruct ? 1 : 0, arguments.length - first);
        if (returnsStruct) {
            passed[0] = allocator;
        }
        var result = call(address, passed);
        if (state != null) {
            state.set(java.lang.foreign.ValueLayout.JAVA_INT, Linker.Option.captureStateLayout()
                    .byteOffset(MemoryLayout.PathElement.groupElement("errno")), errno);
        }
        return result;
    }

    private static MethodHandle handle(MemorySegment target, FunctionDescriptor descriptor, Linker.Option... options) {
        var capturesErrno = false;
        for (var option : options) {
            capturesErrno |= option.toString().contains("CaptureCallState");
        }
        var type = descriptor.toMethodType();
        if (capturesErrno) {
            type = type.insertParameterTypes(0, MemorySegment.class);
        }
        var returnsStruct = descriptor.returnLayout().filter(GroupLayout.class::isInstance).isPresent();
        if (returnsStruct) {
            type = type.insertParameterTypes(0, SegmentAllocator.class);
        }
        if (target == null) {
            type = type.insertParameterTypes(0, MemorySegment.class);
        }
        return MethodHandles.insertArguments(DISPATCH, 0, target, returnsStruct, capturesErrno)
                .asCollector(Object[].class, type.parameterCount()).asType(type);
    }

    @Replaces
    public static MethodHandle downcallHandle(Linker linker, MemorySegment target, FunctionDescriptor descriptor,
                                              Linker.Option[] options) {
        return handle(target, descriptor, options);
    }

    @Replaces
    public static MethodHandle downcallHandle(Linker linker, FunctionDescriptor descriptor, Linker.Option[] options) {
        return handle(null, descriptor, options);
    }

    @Replaces
    public static MemorySegment upcallStub(Linker linker, MethodHandle target, FunctionDescriptor descriptor, Arena arena,
                                           Linker.Option[] options) {
        return pointer(target::invokeWithArguments);
    }

    @Replaces
    public static SymbolLookup defaultLookup(Linker linker) {
        return SimLinker::symbol;
    }

    @Replaces
    public static SymbolLookup libraryLookup(String name, Arena arena) {
        return SimLinker::symbol;
    }

    private static synchronized Optional<MemorySegment> symbol(String name) {
        return Optional.of(SYMBOLS.computeIfAbsent(name, _ -> pointer(arguments -> {
            throw new UnsupportedOperationException("the simulation has no " + name);
        })));
    }
}
