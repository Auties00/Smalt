package com.github.auties00.smalt.capture.internal.linux;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers which playback streams of the sound server a process loopback records, and the process trees
 * and process ids it decides by, without a server.
 */
@DisplayName("sound-server process loopback selection")
class PulseRecorderTest {
    private static final PulseServer.SinkInput PLAYER = new PulseServer.SinkInput(10, 1, 100);
    private static final PulseServer.SinkInput CHILD = new PulseServer.SinkInput(11, 2, 101);
    private static final PulseServer.SinkInput OTHER = new PulseServer.SinkInput(12, 1, 200);
    private static final PulseServer.SinkInput ANONYMOUS = new PulseServer.SinkInput(13, 1, -1);
    private static final List<PulseServer.SinkInput> INPUTS = List.of(PLAYER, CHILD, OTHER, ANONYMOUS);

    @Test
    @DisplayName("the tree's streams are recorded, on any sink; a stream without a process id is not")
    void includeTree() {
        assertEquals(List.of(PLAYER, CHILD), PulseRecorder.recorded(INPUTS, Set.of(100L, 101L), true));
        assertEquals(List.of(), PulseRecorder.recorded(INPUTS, Set.of(300L), true));
    }

    @Test
    @DisplayName("leaving the tree out records every other stream, those without a process id included")
    void excludeTree() {
        assertEquals(List.of(OTHER, ANONYMOUS), PulseRecorder.recorded(INPUTS, Set.of(100L, 101L), false));
        assertEquals(INPUTS, PulseRecorder.recorded(INPUTS, Set.of(300L), false));
    }

    @Test
    @DisplayName("the tree of a process holds it and its running children")
    void tree() throws IOException, InterruptedException {
        var self = ProcessHandle.current().pid();
        var windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        var child = (windows ? new ProcessBuilder("ping", "-n", "10", "127.0.0.1") : new ProcessBuilder("sleep", "10"))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            var tree = PulseRecorder.tree(self);
            assertTrue(tree.contains(self));
            assertTrue(tree.contains(child.pid()), "the child " + child.pid() + " is in " + tree);
            var childTree = PulseRecorder.tree(child.pid());
            assertTrue(childTree.contains(child.pid()) && !childTree.contains(self), "the child's tree is below it: " + childTree);
        } finally {
            child.destroy();
            child.waitFor();
        }
        assertEquals(Set.of(Long.MAX_VALUE), PulseRecorder.tree(Long.MAX_VALUE), "a process that does not exist is its own tree");
    }

    @Test
    @DisplayName("application.process.id is parsed, and is -1 when absent or not a number")
    void processId() {
        assertEquals(4242, PulseServer.processId("4242"));
        assertEquals(4242, PulseServer.processId(" 4242 "));
        assertEquals(-1, PulseServer.processId(null));
        assertEquals(-1, PulseServer.processId("firefox"));
    }
}
