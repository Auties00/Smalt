package com.github.auties00.smalt.capture.internal.linux;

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
     * @return the method return
     * @throws com.github.auties00.smalt.exception.MediaException.Io if the reply is an error, the bus closes the
     * connection or the reply does not arrive in time
     */
    DBusMessage call(DBusMessage call, Duration timeout);

    /**
     * Subscribes to the signals a match rule selects.
     *
     * @param rule the rule, such as {@code type='signal',path='/a/b'}
     * @param timeout how long the bus may take to accept it
     */
    void addMatch(String rule, Duration timeout);

    /**
     * Waits for a signal.
     *
     * @param wanted selects the signal; the others received meanwhile are dropped
     * @param timeout how long to wait
     * @return the signal, or empty when none arrived in time
     * @throws com.github.auties00.smalt.exception.MediaException.Io if the bus closes the connection
     */
    Optional<DBusMessage> awaitSignal(Predicate<DBusMessage> wanted, Duration timeout);

    /**
     * Closes the connection.
     */
    @Override
    void close();
}
