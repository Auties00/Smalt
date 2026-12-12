package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * A session bus with a scripted {@code xdg-desktop-portal}, which answers as the portal's
 * documentation (the {@code org.freedesktop.portal.Request}, {@code ScreenCast} and {@code Camera}
 * interfaces) prescribes.
 *
 * <p>Every message sent is encoded to the wire format and decoded back first, so a call whose
 * arguments do not match its signature fails here as it would on a real bus. A property is answered
 * from {@link #properties}; a request method (one with {@code handle_token} in its options) returns the
 * request path derived from the unique name and the token, and queues the {@code Response} signal
 * {@link #responses} scripts for the method, success with empty results by default; a direct method
 * is answered by {@link #replies}. A method nobody scripted fails as an unknown method would.
 */
final class ScriptedPortalBus implements PortalBus {
    /**
     * The unique name of the connection.
     */
    static final String UNIQUE_NAME = ":1.42";

    /**
     * The values of the properties, by interface and name, such as {@code org.freedesktop.portal.ScreenCast.version}.
     */
    final Map<String, DBusMessage.Variant> properties = new HashMap<>();

    /**
     * The responses of the request methods: the response code and results, from the call's options.
     */
    final Map<String, Function<Map<?, ?>, Response>> responses = new HashMap<>();

    /**
     * The replies of the direct methods: the signature and body of the method return.
     */
    final Map<String, Function<List<Object>, DBusMessage>> replies = new HashMap<>();

    /**
     * The calls received, decoded from their wire format, in order.
     */
    final List<DBusMessage> calls = new ArrayList<>();

    /**
     * The match rules added.
     */
    final List<String> matches = new ArrayList<>();

    /**
     * The signals not yet awaited.
     */
    private final ArrayDeque<DBusMessage> signals = new ArrayDeque<>();

    /**
     * Whether the connection is closed.
     */
    boolean closed;

    /**
     * The serial of the next message.
     */
    private long serial = 1;

    /**
     * A scripted response of a request.
     *
     * @param code the response code: {@code 0} success, {@code 1} cancelled, {@code 2} other
     * @param results the results
     */
    record Response(long code, Map<String, DBusMessage.Variant> results) {
    }

    @Override
    public String uniqueName() {
        return UNIQUE_NAME;
    }

    @Override
    public DBusMessage exchange(DBusMessage call, Duration timeout)
            throws CaptureException.DeviceFailure, CaptureException {
        var bytes = call.encode(serial++);
        var decoded = DBusMessage.decode(bytes, 0, bytes.length, count -> new int[count]);
        calls.add(decoded);
        if ("org.freedesktop.DBus.Properties".equals(decoded.iface()) && "Get".equals(decoded.member())) {
            var value = properties.get(decoded.body().get(0) + "." + decoded.body().get(1));
            if (value == null) {
                return error("org.freedesktop.DBus.Error.UnknownProperty", "no property " + decoded.body().get(1));
            }
            return reply("v", value);
        }
        var member = decoded.member();
        var options = decoded.body().isEmpty() ? null : decoded.body().getLast();
        if (options instanceof Map<?, ?> map && map.get("handle_token") instanceof DBusMessage.Variant token) {
            var path = PortalClient.PORTAL_PATH + "/request/" + UNIQUE_NAME.substring(1).replace('.', '_') + "/" + token.value();
            var script = responses.getOrDefault(member, ignored -> new Response(0, Map.of()));
            var response = script.apply(map);
            signals.add(new DBusMessage(DBusMessage.SIGNAL, 0, serial++, path, "org.freedesktop.portal.Request", "Response",
                    null, 0, null, PortalClient.PORTAL, "ua{sv}", List.of(response.code(), new LinkedHashMap<>(response.results()))));
            return reply("o", path);
        }
        var direct = replies.get(member);
        if (direct == null) {
            return error("org.freedesktop.DBus.Error.UnknownMethod", "no method " + member);
        }
        return direct.apply(decoded.body());
    }

    @Override
    public void addMatch(String rule, Duration timeout) {
        matches.add(rule);
    }

    @Override
    public Optional<DBusMessage> awaitSignal(Predicate<DBusMessage> wanted, Duration timeout)
            throws CaptureException.DeviceFailure, CaptureException {
        while (!signals.isEmpty()) {
            var signal = signals.poll();
            var bytes = signal.encode(signal.serial());
            var decoded = DBusMessage.decode(bytes, 0, bytes.length, count -> new int[count]);
            if (wanted.test(decoded)) {
                return Optional.of(decoded);
            }
        }
        return Optional.empty();
    }

    @Override
    public void close() {
        closed = true;
    }

    /**
     * Builds a method return.
     *
     * @param signature its signature
     * @param body its values
     * @return the reply
     */
    static DBusMessage reply(String signature, Object... body) {
        return new DBusMessage(DBusMessage.METHOD_RETURN, 0, 0, null, null, null, null, 1, null, PortalClient.PORTAL,
                signature, Arrays.asList(body));
    }

    /**
     * Returns the calls of a member.
     *
     * @param member the method name
     * @return the calls, in order
     */
    List<DBusMessage> calls(String member) {
        return calls.stream().filter(call -> member.equals(call.member())).toList();
    }

    /**
     * Returns the members called, properties left out, in order.
     *
     * @return the method names
     */
    List<String> methods() {
        return calls.stream().filter(call -> !"org.freedesktop.DBus.Properties".equals(call.iface())).map(DBusMessage::member).toList();
    }

    /**
     * Returns the options of the only call of a request method.
     *
     * @param member the method name
     * @return the options
     */
    Map<?, ?> options(String member) {
        var matching = calls(member);
        if (matching.size() != 1) {
            throw new AssertionError(member + " was called " + matching.size() + " times");
        }
        return (Map<?, ?>) matching.getFirst().body().getLast();
    }

    /**
     * Builds an error reply.
     */
    private static DBusMessage error(String name, String detail) {
        return new DBusMessage(DBusMessage.ERROR, 0, 0, null, null, null, name, 1, null, PortalClient.PORTAL,
                "s", List.of(detail));
    }
}
