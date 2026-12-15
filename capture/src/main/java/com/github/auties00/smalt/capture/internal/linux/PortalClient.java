package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sends requests to the {@code org.freedesktop.portal.Desktop} service of {@code xdg-desktop-portal}
 * and reads its properties.
 *
 * <p>A portal method that may involve the user returns at once the object path of a request and
 * answers later through the {@code Response} signal of the {@code org.freedesktop.portal.Request}
 * interface of that object: a response code ({@code 0} success, {@code 1} cancelled by the user,
 * {@code 2} ended otherwise) and the results. The request's path is derived from the caller's unique
 * name, its leading colon removed and its dots replaced by underscores, and the {@code handle_token}
 * option, so the signal is subscribed to before the method is called; a portal older than version
 * 0.9 may answer with another path, which is subscribed to as well.
 */
final class PortalClient implements AutoCloseable {
    /**
     * The portal's bus name and object path.
     */
    static final String PORTAL = "org.freedesktop.portal.Desktop", PORTAL_PATH = "/org/freedesktop/portal/desktop";

    /**
     * How long a method call may take.
     */
    static final Duration CALL_TIMEOUT = Duration.ofSeconds(10);

    /**
     * How long a request may take, the user's choice in a dialog included.
     */
    static final Duration RESPONSE_TIMEOUT = Duration.ofMinutes(5);

    /**
     * The counter that makes tokens unique in the process.
     */
    private static final AtomicLong TOKENS = new AtomicLong();

    /**
     * The bus connection.
     */
    private final PortalBus bus;

    /**
     * The portal interface, such as {@code org.freedesktop.portal.ScreenCast}.
     */
    private final String iface;

    /**
     * The feature named in failures, such as {@code screen cast}.
     */
    private final String feature;

    /**
     * Wraps a bus connection.
     *
     * @param bus the connection, closed with this client
     * @param iface the portal interface the requests go to
     * @param feature the feature named in failures
     */
    PortalClient(PortalBus bus, String iface, String feature) {
        this.bus = bus;
        this.iface = iface;
        this.feature = feature;
    }

    /**
     * Fills the options of a request.
     */
    @FunctionalInterface
    interface Options {
        /**
         * Adds request-specific options.
         *
         * @param options the options, which already hold the {@code handle_token}
         */
        void fill(Map<String, DBusMessage.Variant> options);
    }

    /**
     * Reads a property of the portal interface.
     *
     * @param name the property
     * @return its value, or {@code null} when the portal does not have it
     * @throws CaptureException.Unsupported if no portal answers on the bus
     * @throws InterruptedException if the thread is interrupted while it waits for the portal
     */
    Object property(String name) throws CaptureException.Unsupported, InterruptedException {
        var call = DBusMessage.call(PORTAL, PORTAL_PATH, "org.freedesktop.DBus.Properties", "Get", "ss", iface, name);
        DBusMessage reply;
        try {
            reply = bus.exchange(call, CALL_TIMEOUT);
        } catch (CaptureException failure) {
            throw unanswered(failure);
        }
        if (reply.type() == DBusMessage.ERROR) {
            if ("org.freedesktop.DBus.Error.UnknownProperty".equals(reply.errorName())) {
                return null;
            }
            throw unanswered(PortalBus.failure(call, reply));
        }
        return !reply.body().isEmpty() && reply.body().getFirst() instanceof DBusMessage.Variant variant ? variant.value() : null;
    }

    /**
     * Builds the failure of a bus on which the portal does not answer.
     *
     * @param cause why the property could not be read
     * @return the failure
     */
    private CaptureException.Unsupported unanswered(CaptureException cause) {
        return new CaptureException.Unsupported(feature, "no xdg-desktop-portal " + feature
                + " portal answers on the session bus", cause);
    }

    /**
     * Reads an unsigned property of the portal interface.
     *
     * @param name the property
     * @return its value, or {@code 0} when the portal does not have it
     * @throws CaptureException.Unsupported if no portal answers on the bus
     * @throws InterruptedException if the thread is interrupted while it waits for the portal
     */
    long unsignedProperty(String name) throws CaptureException.Unsupported, InterruptedException {
        return property(name) instanceof Long number ? number : 0;
    }

    /**
     * Sends a portal request and waits for its response.
     *
     * @param method the method of the portal interface
     * @param signature the method's signature: an object path and parent window, if any, then the
     * options
     * @param session the object path passed first when the signature starts with {@code o}, else
     * ignored
     * @param options fills the options
     * @return the response's results
     * @throws CaptureException.AccessDenied if the user refuses the request or dismisses its dialog
     * @throws CaptureException if the response is not a success or does not arrive in time
     * @throws InterruptedException if the thread is interrupted while it waits for the portal
     */
    Map<?, ?> request(String method, String signature, String session, Options options)
            throws CaptureException, InterruptedException {
        var token = token();
        var expected = PORTAL_PATH + "/request/" + bus.uniqueName().substring(1).replace('.', '_') + "/" + token;
        bus.addMatch(responseRule(expected), CALL_TIMEOUT);
        var values = new LinkedHashMap<String, DBusMessage.Variant>();
        values.put("handle_token", string(token));
        options.fill(values);
        var arguments = new ArrayList<>();
        if (signature.startsWith("o")) {
            arguments.add(session);
        }
        if (signature.startsWith("os")) {
            arguments.add("");
        }
        arguments.add(values);
        var reply = bus.call(DBusMessage.call(PORTAL, PORTAL_PATH, iface, method, signature, arguments.toArray()),
                CALL_TIMEOUT);
        var handle = reply.body().isEmpty() ? expected : (String) reply.body().getFirst();
        if (!handle.equals(expected)) {
            bus.addMatch(responseRule(handle), CALL_TIMEOUT);
        }
        var response = bus.awaitSignal(signal -> handle.equals(signal.path()) && "Response".equals(signal.member())
                        && signal.signature().equals("ua{sv}"), RESPONSE_TIMEOUT)
                .orElseThrow(() -> new CaptureException.DeviceFailure(method, "the " + feature + " portal did not answer "
                        + method + " within " + RESPONSE_TIMEOUT));
        var code = (Long) response.body().get(0);
        if (code != 0) {
            throw code == 1 ? new CaptureException.AccessDenied(method + " was cancelled by the user")
                    : new CaptureException.DeviceFailure(method, code.intValue(),
                            method + " failed in the " + feature + " portal (response " + code + ")");
        }
        return (Map<?, ?>) response.body().get(1);
    }

    /**
     * Calls a method of the portal interface that answers directly, such as
     * {@code OpenPipeWireRemote}.
     *
     * @param method the name of the method of the portal interface
     * @param signature its signature
     * @param arguments its arguments
     * @return the method return
     * @throws CaptureException if the call fails
     * @throws InterruptedException if the thread is interrupted while it waits for the portal
     */
    DBusMessage call(String method, String signature, Object... arguments) throws CaptureException,
            InterruptedException {
        return bus.call(DBusMessage.call(PORTAL, PORTAL_PATH, iface, method, signature, arguments), CALL_TIMEOUT);
    }

    /**
     * Calls {@code OpenPipeWireRemote} and returns the descriptor of the PipeWire connection.
     *
     * @param session the session path for the screen cast portal, or {@code null} for the camera
     * portal, whose method takes only options
     * @return the descriptor, which the caller owns
     * @throws CaptureException if the call fails or returns no descriptor
     * @throws InterruptedException if the thread is interrupted while it waits for the portal
     */
    int openPipeWireRemote(String session) throws CaptureException, InterruptedException {
        var options = new LinkedHashMap<String, DBusMessage.Variant>();
        var reply = session == null ? call("OpenPipeWireRemote", "a{sv}", options)
                : call("OpenPipeWireRemote", "oa{sv}", session, options);
        if (!reply.signature().equals("h")) {
            throw new CaptureException.DeviceFailure("OpenPipeWireRemote", "OpenPipeWireRemote returned " + reply.signature());
        }
        return (Integer) reply.body().getFirst();
    }

    /**
     * Closes a portal session object.
     *
     * @param session the session's object path
     * @throws CaptureException if the device fails
     * @throws InterruptedException if the thread is interrupted while it waits for the portal
     */
    void closeSession(String session) throws CaptureException, InterruptedException {
        bus.call(DBusMessage.call(PORTAL, session, "org.freedesktop.portal.Session", "Close", ""), CALL_TIMEOUT);
    }

    /**
     * Returns the value of a result.
     *
     * @param results the results of a response
     * @param key the result
     * @return the value
     * @throws CaptureException.DeviceFailure if the result is missing
     */
    Object value(Map<?, ?> results, String key) throws CaptureException.DeviceFailure {
        if (results.get(key) instanceof DBusMessage.Variant variant) {
            return variant.value();
        }
        throw new CaptureException.DeviceFailure(iface, "the " + feature + " portal did not return " + key);
    }

    /**
     * Returns the match rule of the {@code Response} signal of a request object.
     */
    private static String responseRule(String path) {
        return "type='signal',interface='org.freedesktop.portal.Request',member='Response',path='" + path + "'";
    }

    /**
     * Returns a new token, unique in the process, for a request or session handle.
     *
     * @return the token
     */
    static String token() {
        return "smalt" + ProcessHandle.current().pid() + "_" + TOKENS.incrementAndGet();
    }

    /**
     * Wraps a string option.
     *
     * @param value the string
     * @return the variant
     */
    static DBusMessage.Variant string(String value) {
        return new DBusMessage.Variant("s", value);
    }

    /**
     * Wraps an unsigned option.
     *
     * @param value the unsigned 32-bit value
     * @return the variant
     */
    static DBusMessage.Variant unsigned(long value) {
        return new DBusMessage.Variant("u", value);
    }

    /**
     * Closes the bus connection.
     */
    @Override
    public void close() {
        bus.close();
    }
}
