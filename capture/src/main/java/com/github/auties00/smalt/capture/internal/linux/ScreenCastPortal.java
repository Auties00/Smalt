package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Starts a screen cast through the {@code org.freedesktop.portal.ScreenCast} interface of
 * {@code xdg-desktop-portal}, the only way a Wayland client may record the screen or a window.
 *
 * <p>The cast is the portal's sequence of requests ({@link PortalClient}): {@code CreateSession},
 * {@code SelectSources} (one monitor or one window, the pointer embedded, sent as metadata or hidden),
 * {@code Start}, which may show the desktop's dialog where the user picks what to share, and
 * {@code OpenPipeWireRemote}, which returns a descriptor of a PipeWire connection that can see only the
 * shared streams. A response other than success ({@code 1} cancelled by the user, {@code 2} failed)
 * ends the cast.
 *
 * <p>From version 4 of the interface a cast can be remembered: {@code SelectSources} takes a
 * {@code persist_mode} ({@code 1} while the application runs, {@code 2} until the user revokes the
 * permission) and the {@code restore_token} of an earlier cast, with which the portal shares the same
 * source again without asking when it still exists, and {@code Start} answers a remembered cast with a
 * new {@code restore_token}. A token serves once: the portal invalidates it when it hands out its
 * successor. A portal older than version 4 is sent neither option, so its casts are not remembered and
 * its dialog shows every time.
 */
final class ScreenCastPortal implements AutoCloseable {
    /**
     * The screen cast interface.
     */
    static final String SCREEN_CAST = "org.freedesktop.portal.ScreenCast";

    /**
     * The source type of a monitor.
     */
    static final long SOURCE_MONITOR = 1;

    /**
     * The source type of a window.
     */
    static final long SOURCE_WINDOW = 2;

    /**
     * The cursor mode that leaves the pointer out.
     */
    static final long CURSOR_HIDDEN = 1;

    /**
     * The cursor mode that draws the pointer into the frames.
     */
    static final long CURSOR_EMBEDDED = 2;

    /**
     * The cursor mode that sends the pointer as metadata of the stream's buffers.
     */
    static final long CURSOR_METADATA = 4;

    /**
     * The persist mode of a cast that is not remembered.
     */
    static final long PERSIST_NONE = 0;

    /**
     * The persist mode of a cast remembered while the application runs.
     */
    static final long PERSIST_TRANSIENT = 1;

    /**
     * The persist mode of a cast remembered until the user revokes the permission.
     */
    static final long PERSIST_PERSISTENT = 2;

    /**
     * The first version of the interface with {@code persist_mode} and {@code restore_token}.
     */
    static final long RESTORE_VERSION = 4;

    /**
     * The requests.
     */
    private final PortalClient portal;

    /**
     * The session's object path, or {@code null} before {@code CreateSession} answered.
     */
    private String session;

    /**
     * Wraps a portal client.
     */
    private ScreenCastPortal(PortalClient portal) {
        this.portal = portal;
    }

    /**
     * Describes what a cast shares and whether it is remembered.
     *
     * @param sourceType {@link #SOURCE_MONITOR} or {@link #SOURCE_WINDOW}
     * @param cursor whether the frames should show the pointer, when the portal can provide it
     * @param persistMode {@link #PERSIST_NONE}, {@link #PERSIST_TRANSIENT} or {@link #PERSIST_PERSISTENT}
     * @param restoreToken the token of an earlier cast to share again without asking, or {@code null}
     */
    record Selection(long sourceType, boolean cursor, long persistMode, String restoreToken) {
    }

    /**
     * Shares one source through the portal of the session bus and opens the PipeWire connection that
     * streams it.
     *
     * @param selection what to share
     * @return the cast, which the caller closes
     * @throws CaptureException.Unsupported if no session bus or screen cast portal is reachable, or
     * the portal cannot share the source type
     * @throws CaptureException if the portal fails
     * @throws CaptureException.AccessDenied if the user cancels
     * @throws InterruptedException if the thread is interrupted while it waits for the portal
     */
    static Cast start(Selection selection) throws CaptureException, InterruptedException {
        return start(DBusConnection.session(PortalClient.CALL_TIMEOUT), selection);
    }

    /**
     * Shares one source through the portal of a bus and opens the PipeWire connection that streams it.
     *
     * @param bus the connection, owned by the cast from now on
     * @param selection what to share
     * @return the cast, which the caller closes
     * @throws CaptureException.Unsupported if no screen cast portal answers, or it cannot share the
     * source type
     * @throws CaptureException if the portal fails
     * @throws CaptureException.AccessDenied if the user cancels
     * @throws InterruptedException if the thread is interrupted while it waits for the portal
     */
    static Cast start(PortalBus bus, Selection selection) throws CaptureException, InterruptedException {
        var portal = new ScreenCastPortal(new PortalClient(bus, SCREEN_CAST, "screen cast"));
        try {
            return portal.run(selection);
        } catch (Throwable failure) {
            portal.close();
            throw failure;
        }
    }

    /**
     * Runs the requests of a cast.
     */
    private Cast run(Selection selection) throws CaptureException, InterruptedException {
        var sourceType = selection.sourceType();
        var sourceTypes = portal.unsignedProperty("AvailableSourceTypes");
        if ((sourceTypes & sourceType) == 0) {
            throw new CaptureException.Unsupported("screen cast", "the screen cast portal cannot share "
                    + (sourceType == SOURCE_MONITOR ? "monitors" : "windows") + " (source types " + sourceTypes + ")");
        }
        var cursorModes = portal.unsignedProperty("AvailableCursorModes");
        var restorable = portal.unsignedProperty("version") >= RESTORE_VERSION;
        var created = portal.request("CreateSession", "a{sv}", null,
                options -> options.put("session_handle_token", PortalClient.string(PortalClient.token())));
        session = (String) portal.value(created, "session_handle");
        var cursorMode = cursorMode(selection.cursor(), cursorModes);
        portal.request("SelectSources", "oa{sv}", session, options -> {
            options.put("types", PortalClient.unsigned(sourceType));
            options.put("multiple", new DBusMessage.Variant("b", false));
            if ((cursorModes & cursorMode) != 0) {
                options.put("cursor_mode", PortalClient.unsigned(cursorMode));
            }
            if (restorable && selection.restoreToken() != null) {
                options.put("restore_token", PortalClient.string(selection.restoreToken()));
            }
            if (restorable && selection.persistMode() != PERSIST_NONE) {
                options.put("persist_mode", PortalClient.unsigned(selection.persistMode()));
            }
        });
        var started = portal.request("Start", "osa{sv}", session, options -> {
        });
        var streams = streams(started);
        if (streams.isEmpty()) {
            throw new CaptureException.DeviceFailure("Start", "the screen cast portal shared no stream");
        }
        var token = restorable && selection.persistMode() != PERSIST_NONE ? restoreToken(started) : null;
        var pipewire = portal.openPipeWireRemote(session);
        return new Cast(this, streams.getFirst(), pipewire, cursorMode, token);
    }

    /**
     * Reads the {@code restore_token} result of {@code Start}.
     *
     * @param results the results of the response
     * @return the token, or {@code null} when the portal returned none
     */
    static String restoreToken(Map<?, ?> results) {
        return results.get("restore_token") instanceof DBusMessage.Variant variant && variant.value() instanceof String text
                && !text.isEmpty() ? text : null;
    }

    /**
     * Chooses the cursor mode of a cast.
     *
     * <p>A pointer the compositor embeds costs this process nothing and matches the compositor's own
     * rendering, so metadata is used only when it is the one mode that shows the pointer.
     *
     * @param cursor whether the frames should show the pointer
     * @param available the {@code AvailableCursorModes} mask of the portal
     * @return {@link #CURSOR_EMBEDDED}, {@link #CURSOR_METADATA} or {@link #CURSOR_HIDDEN}
     */
    static long cursorMode(boolean cursor, long available) {
        if (!cursor) {
            return CURSOR_HIDDEN;
        }
        if ((available & CURSOR_EMBEDDED) != 0) {
            return CURSOR_EMBEDDED;
        }
        return (available & CURSOR_METADATA) != 0 ? CURSOR_METADATA : CURSOR_HIDDEN;
    }

    /**
     * Reads the {@code streams} result of {@code Start}: {@code a(ua{sv})}, each stream a PipeWire
     * node and its properties.
     *
     * @param results the results of the response
     * @return the streams
     */
    static List<Stream> streams(Map<?, ?> results) {
        if (!(results.get("streams") instanceof DBusMessage.Variant variant) || !variant.signature().equals("a(ua{sv})")) {
            return List.of();
        }
        var streams = new ArrayList<Stream>();
        for (var entry : (List<?>) variant.value()) {
            var fields = (List<?>) entry;
            var node = (Long) fields.get(0);
            var properties = (Map<?, ?>) fields.get(1);
            int[] position = pair(properties.get("position"));
            int[] size = pair(properties.get("size"));
            var type = properties.get("source_type") instanceof DBusMessage.Variant source && source.value() instanceof Long number
                    ? number : 0L;
            var serial = properties.get("pipewire-serial") instanceof DBusMessage.Variant given && given.value() instanceof Long number
                    ? number : 0L;
            streams.add(new Stream(node, position == null ? 0 : position[0], position == null ? 0 : position[1],
                    size == null ? 0 : size[0], size == null ? 0 : size[1], type, serial));
        }
        return streams;
    }

    /**
     * Reads an {@code (ii)} property.
     *
     * @return the two values, or {@code null} when the property is missing or of another type
     */
    private static int[] pair(Object property) {
        if (property instanceof DBusMessage.Variant variant && variant.signature().equals("(ii)")) {
            var fields = (List<?>) variant.value();
            return new int[]{(Integer) fields.get(0), (Integer) fields.get(1)};
        }
        return null;
    }

    /**
     * Closes the session, which ends every stream of the cast, and the bus connection.
     */
    @Override
    public void close() {
        try {
            if (session != null) {
                portal.closeSession(session);
            }
        } catch (CaptureException ignored) {
            // the session ends with the connection anyway
        } catch (InterruptedException interrupted) {
            // as above; the caller's next wait sees the interrupt
            Thread.currentThread().interrupt();
        } finally {
            session = null;
            portal.close();
        }
    }

    /**
     * Describes a shared stream.
     *
     * @param node the PipeWire node
     * @param x the left edge of a monitor in the desktop, or {@code 0}
     * @param y the top edge of a monitor in the desktop, or {@code 0}
     * @param width the logical width, or {@code 0} when the portal did not say
     * @param height the logical height, or {@code 0} when the portal did not say
     * @param sourceType the source type, or {@code 0} when the portal did not say
     * @param serial the serial of the node, which unlike its id never names another node later, or {@code 0} when the
     * portal did not say (before version 6)
     */
    record Stream(long node, int x, int y, int width, int height, long sourceType, long serial) {
    }

    /**
     * A started cast: its stream and the PipeWire connection, which the caller owns.
     *
     * @param portal the portal session, closed with the cast
     * @param stream the shared stream
     * @param pipewire the descriptor of the PipeWire connection
     * @param cursorMode the cursor mode the cast runs in
     * @param restoreToken the token that shares the same source again without asking, or {@code null}
     * when the cast is not remembered
     */
    record Cast(ScreenCastPortal portal, Stream stream, int pipewire, long cursorMode, String restoreToken)
            implements AutoCloseable {
        /**
         * Ends the cast; the PipeWire descriptor belongs to whoever connected with it.
         */
        @Override
        public void close() {
            portal.close();
        }
    }
}
