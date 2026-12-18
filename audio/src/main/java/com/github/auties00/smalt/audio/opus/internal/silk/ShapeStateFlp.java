/* Ports libopus 1.6.1 (silk/float/structs_FLP.h). Copyright Skype Limited; BSD 3-Clause License. Modified for Smalt.
   */
package com.github.auties00.smalt.audio.opus.internal.silk;

/**
 * Holds the noise-shaping analysis state of a SILK encoder channel ({@code silk_shape_state_FLP}).
 */
public final class ShapeStateFlp {
    /**
     * The gain index of the last subframe of the previous frame.
     */
    public byte LastGainIndex;

    /**
     * The smoothed harmonic shaping gain.
     */
    public float HarmShapeGain_smth;

    /**
     * The smoothed spectral tilt.
     */
    public float Tilt_smth;

    /**
     * Creates a zeroed state.
     */
    public ShapeStateFlp() {
    }

    /**
     * Resets every field to zero, as {@code memset} does in the reference.
     */
    public void clear() {
        LastGainIndex = 0;
        HarmShapeGain_smth = 0;
        Tilt_smth = 0;
    }

    /**
     * Records the whole state the object carries between calls, for an encoder checkpoint.
     *
     * @return puts the object back to this time; it may be run more than once
     */
    public Runnable undo() {
        var LastGainIndex = this.LastGainIndex;
        var HarmShapeGain_smth = this.HarmShapeGain_smth;
        var Tilt_smth = this.Tilt_smth;
        return () -> {
            this.LastGainIndex = LastGainIndex;
            this.HarmShapeGain_smth = HarmShapeGain_smth;
            this.Tilt_smth = Tilt_smth;
        };
    }
}
