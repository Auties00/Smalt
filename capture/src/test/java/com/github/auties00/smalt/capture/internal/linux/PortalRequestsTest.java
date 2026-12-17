package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the screen cast and camera portal clients against a scripted portal
 * ({@link ScriptedPortalBus}) and checks the requests they send against the portal documentation
 * (xdg-desktop-portal, {@code org.freedesktop.portal.ScreenCast} version 5 and
 * {@code org.freedesktop.portal.Camera} version 1): the methods in order, the signature and type of every
 * option, the {@code persist_mode} and {@code restore_token} of a remembered cast, which a portal older
 * than version 4 is not sent, and the results read back.
 */
@DisplayName("xdg-desktop-portal requests")
class PortalRequestsTest {
    private static final String SESSION = PortalClient.PORTAL_PATH + "/session/1_42/s";

    /** A screen cast portal of a version that shares monitors and windows, answering Start with a token. */
    private static ScriptedPortalBus screenCast(long version, long sourceTypes, String token) {
        var bus = new ScriptedPortalBus();
        bus.properties.put(ScreenCastPortal.SCREEN_CAST + ".AvailableSourceTypes", new DBusMessage.Variant("u", sourceTypes));
        bus.properties.put(ScreenCastPortal.SCREEN_CAST + ".AvailableCursorModes", new DBusMessage.Variant("u", 1L | 2L | 4L));
        bus.properties.put(ScreenCastPortal.SCREEN_CAST + ".version", new DBusMessage.Variant("u", version));
        bus.responses.put("CreateSession", options -> new ScriptedPortalBus.Response(0,
                Map.of("session_handle", new DBusMessage.Variant("s", SESSION))));
        bus.responses.put("Start", options -> {
            var stream = List.<Object>of(77L, Map.of(
                    "size", new DBusMessage.Variant("(ii)", List.of(800, 600)),
                    "source_type", new DBusMessage.Variant("u", ScreenCastPortal.SOURCE_WINDOW)));
            var results = new java.util.LinkedHashMap<String, DBusMessage.Variant>();
            results.put("streams", new DBusMessage.Variant("a(ua{sv})", List.of(stream)));
            if (token != null) {
                results.put("restore_token", new DBusMessage.Variant("s", token));
            }
            return new ScriptedPortalBus.Response(0, results);
        });
        bus.replies.put("OpenPipeWireRemote", body -> ScriptedPortalBus.reply("h", 0));
        bus.replies.put("Close", body -> ScriptedPortalBus.reply(""));
        return bus;
    }

    private static Object option(Map<?, ?> options, String key) {
        var variant = (DBusMessage.Variant) options.get(key);
        return variant == null ? null : variant.signature() + ":" + variant.value();
    }

    @Test
    @DisplayName("a picked window is cast with a remembered share: types 2, persist_mode 2 and the old token, the new token returned")
    void rememberedWindow() throws CaptureException, InterruptedException {
        var bus = screenCast(5, 1 | 2, "token-2");
        var options = ScreenCaptureOptions.builder().cursor(false).persistence(ScreenCaptureOptions.Persistence.UNTIL_REVOKED)
                .restoreToken("token-1").build();
        try (var cast = ScreenCastPortal.start(bus, PortalScreenSession.selection(ScreenCastPortal.SOURCE_WINDOW, options))) {
            assertEquals(List.of("CreateSession", "SelectSources", "Start", "OpenPipeWireRemote"), bus.methods());
            var select = bus.options("SelectSources");
            assertEquals("u:2", option(select, "types"));
            assertEquals("b:false", option(select, "multiple"));
            assertEquals("u:1", option(select, "cursor_mode"));
            assertEquals("u:2", option(select, "persist_mode"));
            assertEquals("s:token-1", option(select, "restore_token"));
            assertEquals("oa{sv}", bus.calls("SelectSources").getFirst().signature());
            assertEquals(SESSION, bus.calls("SelectSources").getFirst().body().getFirst());
            assertEquals("osa{sv}", bus.calls("Start").getFirst().signature());
            assertEquals("oa{sv}", bus.calls("OpenPipeWireRemote").getFirst().signature());
            assertEquals("token-2", cast.restoreToken());
            assertEquals(new ScreenCastPortal.Stream(77, 0, 0, 800, 600, ScreenCastPortal.SOURCE_WINDOW, 0), cast.stream());
            assertEquals(0, cast.pipewire());
            for (var request : List.of("CreateSession", "SelectSources", "Start")) {
                var token = ((DBusMessage.Variant) bus.options(request).get("handle_token")).value();
                var path = PortalClient.PORTAL_PATH + "/request/1_42/" + token;
                assertTrue(bus.matches.stream().anyMatch(rule -> rule.contains("path='" + path + "'")
                        && rule.contains("member='Response'")), "the Response of " + request + " is subscribed to before the call");
            }
            assertTrue(String.valueOf(option(bus.options("CreateSession"), "session_handle_token")).startsWith("s:smalt"));
        }
        assertEquals(1, bus.calls("Close").size(), "closing the cast closes the portal session");
        assertEquals(SESSION, bus.calls("Close").getFirst().path());
        assertTrue(bus.closed);
    }

    @Test
    @DisplayName("WHILE_RUNNING asks for persist_mode 1; a share not remembered sends neither option and has no token")
    void persistModes() throws CaptureException, InterruptedException {
        var bus = screenCast(4, 1, "token");
        var transientShare = ScreenCaptureOptions.builder().persistence(ScreenCaptureOptions.Persistence.WHILE_RUNNING).build();
        try (var cast = ScreenCastPortal.start(bus, PortalScreenSession.selection(ScreenCastPortal.SOURCE_MONITOR, transientShare))) {
            assertEquals("u:1", option(bus.options("SelectSources"), "persist_mode"));
            assertEquals("u:1", option(bus.options("SelectSources"), "types"));
            assertEquals("u:2", option(bus.options("SelectSources"), "cursor_mode"));
            assertEquals("token", cast.restoreToken());
        }
        var plain = screenCast(4, 1, "token");
        try (var cast = ScreenCastPortal.start(plain, PortalScreenSession.selection(ScreenCastPortal.SOURCE_MONITOR,
                ScreenCaptureOptions.defaults()))) {
            assertNull(option(plain.options("SelectSources"), "persist_mode"));
            assertNull(option(plain.options("SelectSources"), "restore_token"));
            assertNull(cast.restoreToken(), "a token is kept only for a share that asked to be remembered");
        }
    }

    @Test
    @DisplayName("a portal older than version 4 is sent no persist_mode or restore_token, and its cast has no token")
    void oldPortal() throws CaptureException, InterruptedException {
        var bus = screenCast(3, 1 | 2, "ignored");
        var options = ScreenCaptureOptions.builder().persistence(ScreenCaptureOptions.Persistence.UNTIL_REVOKED)
                .restoreToken("token-1").build();
        try (var cast = ScreenCastPortal.start(bus, PortalScreenSession.selection(ScreenCastPortal.SOURCE_WINDOW, options))) {
            var select = bus.options("SelectSources");
            assertFalse(select.containsKey("persist_mode"));
            assertFalse(select.containsKey("restore_token"));
            assertNull(cast.restoreToken());
        }
    }

    @Test
    @DisplayName("a portal that shares no windows refuses a window cast before any request; a cancelled Start fails and closes")
    void refusals() {
        var monitorsOnly = screenCast(5, 1, null);
        var window = PortalScreenSession.selection(ScreenCastPortal.SOURCE_WINDOW, ScreenCaptureOptions.defaults());
        var unsupported = assertThrows(CaptureException.Unsupported.class, () -> ScreenCastPortal.start(monitorsOnly, window));
        assertTrue(unsupported.getMessage().contains("windows"), unsupported.getMessage());
        assertEquals(List.of(), monitorsOnly.methods());
        assertTrue(monitorsOnly.closed);

        var cancelled = screenCast(5, 1 | 2, null);
        cancelled.responses.put("Start", options -> new ScriptedPortalBus.Response(1, Map.of()));
        var failure = assertThrows(CaptureException.AccessDenied.class, () -> ScreenCastPortal.start(cancelled, window));
        assertTrue(failure.getMessage().contains("cancelled by the user"), failure.getMessage());
        assertEquals(1, cancelled.calls("Close").size(), "the session created before the cancel is closed");
        assertTrue(cancelled.closed);

        var noPortal = new ScriptedPortalBus();
        assertThrows(CaptureException.Unsupported.class, () -> ScreenCastPortal.start(noPortal, window));
    }

    @Test
    @DisplayName("the restore token result is read only as a non-empty string")
    void restoreTokenResult() {
        assertEquals("abc", ScreenCastPortal.restoreToken(Map.of("restore_token", new DBusMessage.Variant("s", "abc"))));
        assertNull(ScreenCastPortal.restoreToken(Map.of("restore_token", new DBusMessage.Variant("s", ""))));
        assertNull(ScreenCastPortal.restoreToken(Map.of("restore_token", new DBusMessage.Variant("u", 3L))));
        assertNull(ScreenCastPortal.restoreToken(Map.of()));
    }

    /** A camera portal reporting whether a camera is present. */
    private static ScriptedPortalBus camera(boolean present) {
        var bus = new ScriptedPortalBus();
        bus.properties.put(CameraPortal.CAMERA + ".IsCameraPresent", new DBusMessage.Variant("b", present));
        bus.properties.put(CameraPortal.CAMERA + ".version", new DBusMessage.Variant("u", 1L));
        bus.replies.put("OpenPipeWireRemote", body -> ScriptedPortalBus.reply("h", 0));
        return bus;
    }

    @Test
    @DisplayName("the camera portal is asked AccessCamera, then OpenPipeWireRemote with options only")
    void cameraAccess() throws CaptureException, InterruptedException {
        var bus = camera(true);
        assertEquals(0, CameraPortal.open(bus));
        assertEquals(List.of("AccessCamera", "OpenPipeWireRemote"), bus.methods());
        assertEquals("a{sv}", bus.calls("AccessCamera").getFirst().signature());
        assertEquals(CameraPortal.CAMERA, bus.calls("AccessCamera").getFirst().iface());
        assertEquals("a{sv}", bus.calls("OpenPipeWireRemote").getFirst().signature());
        assertTrue(bus.closed);
    }

    @Test
    @DisplayName("no camera present asks nothing; a denied camera fails; a bus without the portal is unsupported")
    void cameraRefusals() throws CaptureException, InterruptedException {
        var absent = camera(false);
        assertEquals(-1, CameraPortal.open(absent));
        assertEquals(List.of(), absent.methods());

        var denied = camera(true);
        denied.responses.put("AccessCamera", options -> new ScriptedPortalBus.Response(1, Map.of()));
        var failure = assertThrows(CaptureException.AccessDenied.class, () -> CameraPortal.open(denied));
        assertTrue(failure.getMessage().contains("AccessCamera was cancelled"), failure.getMessage());
        assertEquals(List.of("AccessCamera"), denied.methods());
        assertTrue(denied.closed);

        assertThrows(CaptureException.Unsupported.class, () -> CameraPortal.open(new ScriptedPortalBus()));
    }
}
