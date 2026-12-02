package com.github.auties00.smalt.capture.audio;

/**
 * Which processes a {@linkplain AudioDevices#openProcessLoopback(ProcessHandle, ProcessLoopbackMode,
 * AudioStreamOptions) process loopback} records, relative to its target process.
 *
 * <p>The tree of a process is the process and its descendants. This enum may gain constants in later
 * releases; a {@code switch} over it needs a {@code default} branch.
 */
public enum ProcessLoopbackMode {
    /**
     * Records the sound the target process and its descendants play: the sound of one application.
     */
    INCLUDE_TREE,

    /**
     * Records the sound every other process plays: the sound of the system without one application, such
     * as the far-end reference of an echo canceller without the application's own voice prompts, or a
     * screen recording without the recorder's sounds.
     */
    EXCLUDE_TREE
}
