package com.github.auties00.smalt.subtitle;

/**
 * The TTML profiles Smalt writes text subtitles in.
 *
 * <p>Every profile writes the cues as paragraphs in regions of the frame with a media time base and a 32 by 15 cell
 * grid, and carries what the profile permits of the cue styles: bold, italic, underline, colors, background colors,
 * font families, font sizes and placements in every profile; strikeout, outlines and shadows where the profile has
 * them. A cue's speaker is a {@code ttm:agent} of the document, and a karaoke cue shows each syllable from the time
 * it is sung. Colors keep their alpha, so an opacity travels in them.
 */
public enum TtmlProfile {
    /**
     * The IMSC 1.0.1 text profile (W3C), designated by {@code ttp:profile}: TTML1 inline styles, the text outline
     * (at most a tenth of the font size), and karaoke syllables hidden by {@code tts:visibility} until a
     * {@code set} element shows them. Shadows are not written.
     */
    IMSC1_TEXT,

    /**
     * The IMSC 1.1 text profile (W3C), designated by {@code ttp:contentProfiles}: the IMSC 1.0.1 text profile
     * with the TTML2 text shadow.
     */
    IMSC1_1_TEXT,

    /**
     * EBU-TT-D (EBU Tech 3380), the profile of the DVB TTML subtitles of ETSI EN 303 560 and of HbbTV: styles are
     * referenced from the head rather than written inline, every length is a percentage, every paragraph has an
     * identifier, and the document declares its conformance with {@code ebuttm:conformsToStandard}. EBU-TT-D has
     * no strikeout, outline, shadow, visibility or animation, so those are not written and a karaoke syllable is a
     * span that begins when it is sung.
     */
    EBU_TT_D,

    /**
     * SMPTE-TT (SMPTE ST 2052-1:2013), the full TTML1 profile with the SMPTE extensions, designated by
     * {@code ttp:profile}: the IMSC 1.0.1 text profile's vocabulary without its outline limit. Shadows are not
     * written.
     */
    SMPTE_TT
}
