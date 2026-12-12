package com.github.auties00.smalt.internal.subtitle.render;

import com.github.auties00.smalt.exception.MediaException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Chooses the face that draws each character, from a list of faces: the faces of the requested
 * family, or the face with the requested full or PostScript name, best matching the requested weight
 * and slant; then the faces of the default family; then any face, in list order.
 *
 * <p>The matching ports the font selection of libass (ISC License, {@code ass_fontselect.c},
 * {@code find_font} and {@code font_attributes_similarity}): a face of the family scores 1 for a
 * missing requested italic and 4 for an unrequested one, plus {@code 73 * |weight - requested| / 256},
 * the face's weight raised by 120 when it would be emboldened; a face whose full or PostScript name is
 * the requested name scores 0 and is taken at once; among the faces that map the character, the
 * lowest score wins, the first in list order on ties. Instances are immutable and thread-safe.
 */
public final class FontSet {
    private final List<FontFace> faces;
    private final String defaultFamily;

    /**
     * Constructs a set.
     *
     * @param faces the faces, in priority order; at least one
     * @param defaultFamily the family used when the requested one draws nothing, or {@code null}
     */
    public FontSet(List<FontFace> faces, String defaultFamily) {
        if (faces.isEmpty()) {
            throw new IllegalArgumentException("a font set needs a face");
        }
        this.faces = List.copyOf(faces);
        this.defaultFamily = defaultFamily;
    }

    /**
     * {@return the faces, in priority order}
     */
    public List<FontFace> faces() {
        return faces;
    }

    /**
     * {@return the first face}
     */
    public FontFace primary() {
        return faces.getFirst();
    }

    /**
     * Returns a copy with more faces after these.
     *
     * @param more the faces to add
     * @return the set
     */
    public FontSet with(List<FontFace> more) {
        var all = new ArrayList<>(faces);
        all.addAll(more);
        return new FontSet(all, defaultFamily);
    }

    /**
     * Chooses the face of a character.
     *
     * @param family the requested family, or empty for none
     * @param weight the requested weight (400 regular, 700 bold)
     * @param italic whether italic is requested
     * @param codePoint the character, or 0 for none in particular
     * @return the face
     */
    public FontFace select(String family, int weight, boolean italic, int codePoint) throws MediaException.Malformed {
        var found = family.isEmpty() ? null : find(family.toLowerCase(Locale.ROOT), weight, italic, codePoint);
        if (found == null && defaultFamily != null) {
            found = find(defaultFamily.toLowerCase(Locale.ROOT), weight, italic, codePoint);
        }
        if (found == null) {
            for (var face : faces) {
                if (codePoint == 0 || face.has(codePoint)) {
                    return face;
                }
            }
            return faces.getFirst();
        }
        return found;
    }

    private FontFace find(String name, int weight, boolean italic, int codePoint) throws MediaException.Malformed {
        FontFace selected = null;
        var best = Integer.MAX_VALUE;
        for (var face : faces) {
            int score;
            if (face.inFamily(name)) {
                score = similarity(face, weight, italic);
            } else if (face.hasName(name)) {
                score = 0;
            } else {
                continue;
            }
            if (score < best) {
                if (codePoint != 0 && !face.has(codePoint)) {
                    continue;
                }
                best = score;
                selected = face;
            }
            if (score == 0) {
                break;
            }
        }
        return selected;
    }

    /**
     * {@return the mismatch score of a face for a request, lower being better}
     *
     * @param face the candidate face
     * @param weight the requested weight
     * @param italic whether italic is requested
     */
    static int similarity(FontFace face, int weight, boolean italic) {
        var score = 0;
        var faceItalic = face.font().isItalic();
        if (italic && !faceItalic) {
            score += 1;
        } else if (!italic && faceItalic) {
            score += 4;
        }
        var faceWeight = face.font().weight();
        if (weight > faceWeight + 150 && !face.font().isBold()) {
            faceWeight += 120;
        }
        return score + 73 * Math.abs(faceWeight - weight) / 256;
    }
}
