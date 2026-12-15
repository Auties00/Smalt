package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.exception.CaptureException;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * Hides the windows a screen capture leaves out, for as long as the capture runs.
 *
 * <p>Windows can leave a window out of every capture of the desktop through its display affinity:
 * {@code SetWindowDisplayAffinity(window, WDA_EXCLUDEFROMCAPTURE)} (Windows 10 2004 and later) makes
 * desktop duplication, GDI and Windows Graphics Capture see what lies under the window. Only the process
 * that owns a window may change its affinity, so only the calling process's windows can be left out; the
 * affinity each window had is restored when the capture closes.
 */
final class ExcludedWindows {
    /**
     * No window hidden.
     */
    static final ExcludedWindows NONE = new ExcludedWindows(List.of(), new int[0]);

    /**
     * {@code WDA_NONE}.
     */
    private static final int WDA_NONE = 0;

    /**
     * {@code WDA_EXCLUDEFROMCAPTURE}.
     */
    static final int WDA_EXCLUDEFROMCAPTURE = 0x11;

    /**
     * The handles of the hidden windows.
     */
    private final List<MemorySegment> handles;

    /**
     * The affinity each window had before.
     */
    private final int[] previous;

    private ExcludedWindows(List<MemorySegment> handles, int[] previous) {
        this.handles = handles;
        this.previous = previous;
    }

    /**
     * Hides windows from captures of the desktop.
     *
     * @param windows the windows to leave out
     * @return the hidden windows, to {@linkplain #restore() restore} when the capture closes
     * @throws CaptureException.DeviceUnavailable if a window no longer exists
     * @throws CaptureException.Unsupported if a window belongs to another process, or the system cannot
     * leave windows out of captures
     */
    static ExcludedWindows hide(List<CaptureDevice.Window> windows)
            throws CaptureException.Unsupported, CaptureException.DeviceUnavailable {
        if (windows.isEmpty()) {
            return NONE;
        }
        if (!TopWindows.available()) {
            throw new CaptureException.Unsupported("excluded windows", "the window functions of user32.dll are not available");
        }
        var self = ProcessHandle.current().pid();
        var handles = new ArrayList<MemorySegment>(windows.size());
        for (var window : windows) {
            var handle = TopWindows.handle(window.id());
            if (handle.equals(MemorySegment.NULL) || !TopWindows.exists(handle)) {
                throw new CaptureException.DeviceUnavailable("the window " + window.name() + " no longer exists");
            }
            var owner = TopWindows.processId(handle);
            if (owner != self) {
                throw new CaptureException.Unsupported("excluded windows", "Windows leaves only the windows of the calling"
                        + " process out of a capture, and the window " + window.name() + " belongs to process " + owner);
            }
            handles.add(handle);
        }
        var previous = new int[handles.size()];
        for (var i = 0; i < handles.size(); i++) {
            var handle = handles.get(i);
            previous[i] = Math.max(WDA_NONE, TopWindows.displayAffinity(handle));
            if (!TopWindows.setDisplayAffinity(handle, WDA_EXCLUDEFROMCAPTURE)) {
                new ExcludedWindows(handles.subList(0, i), previous).restore();
                throw new CaptureException.Unsupported("excluded windows",
                        "the system refused to leave the window "
                        + windows.get(i).name() + " out of captures; WDA_EXCLUDEFROMCAPTURE needs Windows 10 2004 or later");
            }
        }
        return new ExcludedWindows(List.copyOf(handles), previous);
    }

    /**
     * Gives the hidden windows back the affinity they had; a window closed meanwhile is skipped.
     */
    void restore() {
        for (var i = 0; i < handles.size(); i++) {
            var handle = handles.get(i);
            if (TopWindows.exists(handle)) {
                TopWindows.setDisplayAffinity(handle, previous[i]);
            }
        }
    }
}
