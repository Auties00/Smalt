package com.github.auties00.smalt.capture.audio;

/**
 * Whether the operating system's echo canceller processes the audio of a capture session, as
 * {@link AudioCaptureSession#voiceProcessing()} reports it.
 *
 * <p>The state answers the question an application needs answered: whether it must cancel the echo itself, with an
 * echo canceller of its own such as Smalt's {@code VoiceProcessor}, or leave it to the operating system. It describes
 * echo cancellation only; noise suppression and gain control may run with it or without it.
 *
 * <p>This enum may gain constants in later releases; a {@code switch} over it needs a {@code default} branch.
 */
public enum VoiceProcessingState {
    /**
     * The session did not ask for voice processing: its {@link AudioStreamOptions#voiceProcessing()} is
     * {@code false}, or it is a loopback, which never takes it. The input is recorded without the operating system's
     * call processing.
     */
    OFF,

    /**
     * The session asked for voice processing, and an echo canceller of the operating system cancels in its audio the
     * echo of what the system plays.
     */
    APPLIED,

    /**
     * The session asked for voice processing, and no echo canceller of the operating system cancels in its audio the
     * echo of what the system plays: the device's driver or the sound server has none for it, it is turned off, the
     * stream was moved off it, or it cancels the echo of another output than the one the system plays on (macOS, after
     * the default output changed; its noise suppression and gain control go on). The device itself may still cancel
     * echo, as some headsets and speakerphones do, which no operating system reports.
     */
    NOT_APPLIED,

    /**
     * Whether an echo canceller of the operating system processes the session's audio is not known: the session asked
     * for voice processing and the operating system does not tell, or the session comes from an implementation that
     * does not report the state.
     */
    UNKNOWN
}
