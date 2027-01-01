package com.github.auties00.smalt.capture.harness.live;

import java.io.IOException;

/** A player or a recorder that owes nothing to Smalt. */
interface SoundLine extends AutoCloseable {
    /** Starts playing or recording and returns once it does. */
    void go() throws IOException, InterruptedException;

    /** Stops a recorder and returns what it recorded, two channels. */
    float[][] recorded() throws IOException, InterruptedException;

    /** {@return the process that plays or records} */
    ProcessHandle handle();

    @Override
    void close() throws InterruptedException;
}
