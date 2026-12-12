package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The part of a session bus connection that the {@code xdg-desktop-portal} clients use: method calls,
 * signal subscriptions and the wait for a signal.
 *
 * <p>{@link DBusConnection} is the implementation that speaks to the bus; the portal clients
 * ({@link ScreenCastPortal}, {@link CameraPortal}) take this interface so that the sequence of
 * requests they send can be checked against a scripted bus.
 */
interface PortalBus extends AutoCloseable {
    /**
     * {@return the unique name the bus gave the connection, such as {@code :1.42}}
     */
    String uniqueName();

    /**
     * Sends a method call and waits for its reply.
     *
     * @param call the method call, without a serial
     * @param timeout how long to wait
     * @return the reply, a method return or an error
     * @throws CaptureException if the bus closes the connection or the reply does not arrive in time
     * @throws InterruptedException if the thread is interrupted while it waits for the reply
     */
    DBusMessage exchange(DBusMessage call, Duration timeout) throws CaptureException.DeviceFailure, CaptureException,
            InterruptedException;

    /**
     * Sends a method call and waits for its method return.
     *
     * @implSpec The default implementation turns an error reply of {@link #exchange(DBusMessage, Duration)} into
     * the failure it describes.
     *
     * @param call the method call, without a serial
     * @param timeout how long to wait
     * @return the method return
     * @throws CaptureException if the reply is an error, the bus closes the connection or the reply does not
     * arrive in time
     * @throws CaptureException.AccessDenied if the reply is an error that refuses the caller
     * @throws InterruptedException if the thread is interrupted while it waits for the reply
     */
    default DBusMessage call(DBusMessage call, Duration timeout) throws CaptureException, InterruptedException {
        var reply = exchange(call, timeout);
        if (reply.type() == DBusMessage.ERROR) {
            throw failure(call, reply);
        }
        return reply;
    }

    /**
     * Builds the failure an error reply describes.
     *
     * @param call the method call
     * @param reply the error reply
     * @return the failure
     */
    static CaptureException failure(DBusMessage call, DBusMessage reply) {
        var operation = call.iface() + "." + call.member();
        var message = operation + " failed with " + reply.errorName()
                + (reply.body().isEmpty() ? "" : ": " + reply.body().getFirst());
        return switch (reply.errorName()) {
            case "org.freedesktop.DBus.Error.AccessDenied", "org.freedesktop.portal.Error.NotAllowed" ->
                    new CaptureException.AccessDenied(message);
            case null, default -> new CaptureException.DeviceFailure(operation, message);
        };
    }

    /**
     * Subscribes to the signals a match rule selects.
     *
     * @param rule the rule, such as {@code type='signal',path='/a/b'}
     * @param timeout how long the bus may take to accept it
     * @throws CaptureException if the bus refuses the rule, closes the connection or does not answer in time
     * @throws InterruptedException if the thread is interrupted while it waits for the bus
     */
    void addMatch(String rule, Duration timeout) throws CaptureException, InterruptedException;

    /**
     * Waits for a signal.
     *
     * @param wanted selects the signal; the others received meanwhile are dropped
     * @param timeout how long to wait
     * @return the signal, or empty when none arrived in time
     * @throws CaptureException if the bus closes the connection
     * @throws InterruptedException if the thread is interrupted while it waits for the signal
     */
    Optional<DBusMessage> awaitSignal(Predicate<DBusMessage> wanted, Duration timeout)
            throws CaptureException.DeviceFailure, CaptureException, InterruptedException;

    /**
     * Closes the connection.
     */
    @Override
    void close() throws CaptureException.DeviceFailure;
}
