package com.github.auties00.smalt.capture.internal.macos;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * Selects the CoreAudio process objects of a process tree from a simulated client list, on every system.
 */
@DisplayName("CoreAudio process tap selection")
class CoreAudioProcessesTest {
    @Test
    @DisplayName("the tree's clients are selected, its running children among them, and nothing else")
    void tree() throws IOException, InterruptedException {
        var self = ProcessHandle.current().pid();
        var windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        var child = (windows ? new ProcessBuilder("ping", "-n", "10", "127.0.0.1") : new ProcessBuilder("sleep", "10"))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            var clients = new int[][]{{71, 72, 73, 74}, {(int) self, 1, (int) child.pid(), -1}};
            assertArrayEquals(new int[]{71, 73}, CoreAudioBackend.processObjects(self, clients));
            assertArrayEquals(new int[]{73}, CoreAudioBackend.processObjects(child.pid(), clients));
            assertArrayEquals(new int[0], CoreAudioBackend.processObjects(Integer.MAX_VALUE, clients));
            assertArrayEquals(new int[0], CoreAudioBackend.processObjects(self, new int[][]{new int[0], new int[0]}));
        } finally {
            child.destroy();
            child.waitFor();
        }
    }
}
