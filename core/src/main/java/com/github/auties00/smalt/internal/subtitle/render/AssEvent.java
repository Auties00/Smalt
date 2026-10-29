package com.github.auties00.smalt.internal.subtitle.render;

/**
 * Holds one ASS event to render.
 *
 * @param key the identity of the event across frames, which keeps a placed event where it was placed
 * @param start the start time in milliseconds
 * @param duration the duration in milliseconds
 * @param layer the layer, higher drawn later
 * @param readOrder the order of the event in the script
 * @param style the style name
 * @param marginL the left margin override, 0 for the style's
 * @param marginR the right margin override, 0 for the style's
 * @param marginV the vertical margin override, 0 for the style's
 * @param effect the transition effect, empty for none
 * @param text the text with its override blocks
 */
public record AssEvent(Object key, long start, long duration, int layer, long readOrder, String style, int marginL,
                       int marginR, int marginV, String effect, String text) {
}
