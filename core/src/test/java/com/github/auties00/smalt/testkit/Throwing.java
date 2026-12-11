package com.github.auties00.smalt.testkit;

/**
 * Functional interfaces of the test kit whose method may throw any exception, for test helpers that run code
 * reading a source or writing a sink.
 */
public final class Throwing {
    private Throwing() {
        throw new AssertionError("no instances");
    }

    /**
     * A {@link java.lang.Runnable} that may throw.
     */
    @FunctionalInterface
    public interface Runnable {
        /**
         * Runs the action.
         *
         * @throws Exception if the action fails
         */
        void run() throws Exception;
    }

    /**
     * A {@link java.util.function.Supplier} that may throw.
     *
     * @param <T> the result type
     */
    @FunctionalInterface
    public interface Supplier<T> {
        /**
         * Computes the result.
         *
         * @return the result
         * @throws Exception if the computation fails
         */
        T get() throws Exception;
    }

    /**
     * A {@link java.util.function.Function} that may throw.
     *
     * @param <T> the argument type
     * @param <R> the result type
     */
    @FunctionalInterface
    public interface Function<T, R> {
        /**
         * Computes the result.
         *
         * @param value the argument
         * @return the result
         * @throws Exception if the computation fails
         */
        R apply(T value) throws Exception;
    }

    /**
     * A {@link java.util.function.BiFunction} that may throw.
     *
     * @param <T> the first argument type
     * @param <U> the second argument type
     * @param <R> the result type
     */
    @FunctionalInterface
    public interface BiFunction<T, U, R> {
        /**
         * Computes the result.
         *
         * @param first the first argument
         * @param second the second argument
         * @return the result
         * @throws Exception if the computation fails
         */
        R apply(T first, U second) throws Exception;
    }

    /**
     * A {@link java.util.function.Consumer} that may throw.
     *
     * @param <T> the argument type
     */
    @FunctionalInterface
    public interface Consumer<T> {
        /**
         * Consumes a value.
         *
         * @param value the value
         * @throws Exception if the action fails
         */
        void accept(T value) throws Exception;
    }

    /**
     * A {@link java.util.function.BiConsumer} that may throw.
     *
     * @param <T> the first argument type
     * @param <U> the second argument type
     */
    @FunctionalInterface
    public interface BiConsumer<T, U> {
        /**
         * Consumes two values.
         *
         * @param first the first value
         * @param second the second value
         * @throws Exception if the action fails
         */
        void accept(T first, U second) throws Exception;
    }

    /**
     * A {@link java.util.function.UnaryOperator} that may throw.
     *
     * @param <T> the operand type
     */
    @FunctionalInterface
    public interface UnaryOperator<T> extends Function<T, T> {
    }

    /**
     * A {@link java.util.function.IntSupplier} that may throw.
     */
    @FunctionalInterface
    public interface IntSupplier {
        /**
         * Computes the result.
         *
         * @return the result
         * @throws Exception if the computation fails
         */
        int getAsInt() throws Exception;
    }

    /**
     * A {@link java.util.function.IntFunction} that may throw.
     *
     * @param <R> the result type
     */
    @FunctionalInterface
    public interface IntFunction<R> {
        /**
         * Computes the result.
         *
         * @param value the argument
         * @return the result
         * @throws Exception if the computation fails
         */
        R apply(int value) throws Exception;
    }

    /**
     * Runs an action on the value of an optional, as {@link java.util.Optional#ifPresent} does.
     *
     * @param <T> the value type
     * @param optional the optional
     * @param action the action
     * @throws Exception if the action fails
     */
    public static <T> void ifPresent(java.util.Optional<T> optional, Consumer<? super T> action) throws Exception {
        if (optional.isPresent()) {
            action.accept(optional.get());
        }
    }

    /**
     * Maps the value of an optional, as {@link java.util.Optional#map} does.
     *
     * @param <T> the value type
     * @param <R> the result type
     * @param optional the optional
     * @param mapper the mapping
     * @return the mapped optional
     * @throws Exception if the mapping fails
     */
    public static <T, R> java.util.Optional<R> map(java.util.Optional<T> optional, Function<? super T, ? extends R> mapper)
            throws Exception {
        return optional.isPresent() ? java.util.Optional.ofNullable(mapper.apply(optional.get())) : java.util.Optional.empty();
    }

    /**
     * Maps the value of an optional to an optional, as {@link java.util.Optional#flatMap} does.
     *
     * @param <T> the value type
     * @param <R> the result type
     * @param optional the optional
     * @param mapper the mapping
     * @return the mapped optional
     * @throws Exception if the mapping fails
     */
    public static <T, R> java.util.Optional<R> flatMap(java.util.Optional<T> optional,
                                                      Function<? super T, ? extends java.util.Optional<? extends R>> mapper)
            throws Exception {
        if (optional.isEmpty()) {
            return java.util.Optional.empty();
        }
        @SuppressWarnings("unchecked")
        var result = (java.util.Optional<R>) mapper.apply(optional.get());
        return result;
    }

    /**
     * Runs an action on every element, as {@link Iterable#forEach} does.
     *
     * @param <T> the element type
     * @param elements the elements
     * @param action the action
     * @throws Exception if the action fails
     */
    public static <T> void forEach(Iterable<T> elements, Consumer<? super T> action) throws Exception {
        for (var element : elements) {
            action.accept(element);
        }
    }

    /**
     * Runs an action on every element of a stream, in encounter order.
     *
     * @param <T> the element type
     * @param elements the elements
     * @param action the action
     * @throws Exception if the action fails
     */
    public static <T> void forEach(java.util.stream.Stream<T> elements, Consumer<? super T> action) throws Exception {
        for (var iterator = elements.iterator(); iterator.hasNext(); ) {
            action.accept(iterator.next());
        }
    }

    /**
     * Computes the value of a static field while its class initializes.
     *
     * @param <T> the value type
     * @param value computes the value
     * @return the value
     * @throws ExceptionInInitializerError if the computation fails
     */
    public static <T> T initialized(Supplier<T> value) {
        try {
            return value.get();
        } catch (RuntimeException | Error exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }
}
