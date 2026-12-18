/* Ports libopus 1.6.1 (silk/structs.h). Copyright Skype Limited; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.audio.opus.internal.silk;

/**
 * Holds the state of the variable cutoff low-pass filter used for bandwidth transitions.
 *
 * @implNote This implementation keeps the libopus field names.
 */
public final class LpState {
    /**
     * The low-pass filter state.
     */
    public final int[] In_LP_State = new int[2];

    /**
     * The transition counter, mapped to a cutoff frequency.
     */
    public int transition_frame_no;

    /**
     * The operating mode: negative to switch down, positive to switch up, zero to do nothing.
     */
    public int mode;

    /**
     * The last sampling rate before a bandwidth switching reset, or zero.
     */
    public int saved_fs_kHz;

    /**
     * The interpolated feed-forward coefficients of the current transition frame, in Q28.
     */
    final int[] B_Q28 = new int[Define.TRANSITION_NB];

    /**
     * The interpolated feedback coefficients of the current transition frame, in Q28.
     */
    final int[] A_Q28 = new int[Define.TRANSITION_NA];

    /**
     * Creates a zeroed state.
     */
    public LpState() {
    }

    /**
     * Zeroes every field, like {@code silk_memset} of the structure.
     */
    public void clear() {
        In_LP_State[0] = 0;
        In_LP_State[1] = 0;
        transition_frame_no = 0;
        mode = 0;
        saved_fs_kHz = 0;
    }

    /**
     * Records the whole state the object carries between calls, for an encoder checkpoint.
     *
     * @return puts the object back to this time; it may be run more than once
     */
    public Runnable undo() {
        var In_LP_State = this.In_LP_State.clone();
        var transition_frame_no = this.transition_frame_no;
        var mode = this.mode;
        var saved_fs_kHz = this.saved_fs_kHz;
        var B_Q28 = this.B_Q28.clone();
        var A_Q28 = this.A_Q28.clone();
        return () -> {
            System.arraycopy(In_LP_State, 0, this.In_LP_State, 0, In_LP_State.length);
            this.transition_frame_no = transition_frame_no;
            this.mode = mode;
            this.saved_fs_kHz = saved_fs_kHz;
            System.arraycopy(B_Q28, 0, this.B_Q28, 0, B_Q28.length);
            System.arraycopy(A_Q28, 0, this.A_Q28, 0, A_Q28.length);
        };
    }
}
