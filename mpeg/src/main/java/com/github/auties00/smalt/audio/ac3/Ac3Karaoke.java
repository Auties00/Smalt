package com.github.auties00.smalt.audio.ac3;

/**
 * Enumerates how an {@link Ac3Decoder} reproduces a karaoke program, as ATSC A/52 Annex C (ETSI TS 102 366 Annex C)
 * describes it.
 *
 * <p>A program is karaoke when its {@code bsmod} is 7 and it has two or more channels ({@link Ac3ServiceType#KARAOKE}).
 * Its channels then carry the music in L and R, a guide melody M in the center channel, and one or two vocals V1 and
 * V2 in the surround channels. Every mode but {@link #OFF} reproduces such a program on the left, right and center
 * loudspeakers (3/0) when {@link Ac3DecoderOptions#downmix()} is {@link Ac3Downmix#NONE}, on two channels (2/0) for a
 * stereo downmix, and as the sum of the 2/0 reproduction for {@link Ac3Downmix#MONO}; the LFE channel is not
 * reproduced. The coefficients are those of Annex C tables C.2.2 and C.2.3, with {@code clev} and {@code slev} the
 * Lo/Ro center and surround mix levels of the stream, scaled down together so that no output can exceed full scale.
 * Programs that are not karaoke decode as {@link #OFF} decodes them, whatever the mode.
 */
public enum Ac3Karaoke {
    /**
     * Decodes a karaoke program as any other program: its coded channels, or the selected downmix of them, as a
     * decoder unaware of the karaoke mode does.
     */
    OFF,

    /**
     * Reproduces the program as a karaoke-aware decoder does (Annex C table C.2.2): the music, the guide melody at
     * {@code clev}, and the vocals at the level {@code slev} the program provider set; a single vocal plays from the
     * center, a pair from the left (V1) and right (V2).
     */
    AWARE,

    /**
     * Reproduces the program as a karaoke-capable decoder does when the listener selects no vocal (Annex C table
     * C.2.3): the music and the guide melody only.
     */
    NO_VOCALS,

    /**
     * Reproduces the program as a karaoke-capable decoder does when the listener selects the vocal V1 (Annex C table
     * C.2.3), from the center at full level.
     */
    VOCAL_1,

    /**
     * Reproduces the program as a karaoke-capable decoder does when the listener selects the vocal V2 (Annex C table
     * C.2.3), from the center at full level; a program with a single vocal then plays without vocal.
     */
    VOCAL_2,

    /**
     * Reproduces the program as a karaoke-capable decoder does when the listener selects both vocals (Annex C table
     * C.2.3): V1 from the left and V2 from the right at full level; a program with a single vocal plays it as
     * {@link #VOCAL_1} does.
     */
    BOTH_VOCALS
}
