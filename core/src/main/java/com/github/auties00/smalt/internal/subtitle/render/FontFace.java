package com.github.auties00.smalt.internal.subtitle.render;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.font.GlyphPath;
import com.github.auties00.smalt.internal.font.OpenTypeLayout;
import com.github.auties00.smalt.internal.font.TrueTypeFont;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Holds one font face for rendering: its outlines, layout tables, names and style, and a cache of its
 * glyph outlines.
 *
 * <p>Instances are thread-safe.
 */
public final class FontFace {
    private final TrueTypeFont font;
    private final OpenTypeLayout layout;
    private final List<String> families;
    private final List<String> fullNames;
    private final String postScriptName;
    private final ConcurrentHashMap<Integer, GlyphPath> paths = new ConcurrentHashMap<>();

    /**
     * Constructs a face.
     *
     * @param font the font the face draws with
     */
    public FontFace(TrueTypeFont font) throws MediaException.Malformed {
        this.font = font;
        this.layout = OpenTypeLayout.of(font);
        this.families = font.familyNames().stream().map(name -> name.toLowerCase(Locale.ROOT)).toList();
        this.fullNames = font.fullNames().stream().map(name -> name.toLowerCase(Locale.ROOT)).toList();
        this.postScriptName = font.postScriptName() == null ? null : font.postScriptName().toLowerCase(Locale.ROOT);
    }

    /**
     * {@return the font}
     */
    public TrueTypeFont font() {
        return font;
    }

    /**
     * {@return the layout tables}
     */
    public OpenTypeLayout layout() {
        return layout;
    }

    /**
     * {@return whether the face is in a family, ignoring case}
     *
     * @param family the family name, lowercase
     */
    boolean inFamily(String family) {
        return families.contains(family);
    }

    /**
     * Returns whether the face has a full or PostScript name: its PostScript name for PostScript
     * outlines and its full name otherwise, when only one of them matches, as libass (ISC License)
     * matches.
     *
     * @param name the name, lowercase
     * @return whether the name matches
     */
    boolean hasName(String name) {
        var full = fullNames.contains(name);
        var postScript = name.equals(postScriptName);
        if (full == postScript) {
            return full;
        }
        return font.isPostScript() ? postScript : full;
    }

    /**
     * {@return whether the face maps a character}
     *
     * @param codePoint the character
     */
    public boolean has(int codePoint) throws MediaException.Malformed {
        return font.glyph(codePoint) != 0;
    }

    /**
     * {@return the outline of a glyph, in design units with y up}
     *
     * @param glyph the glyph index
     */
    public GlyphPath path(int glyph) throws MediaException.Malformed, MediaException.LimitExceeded {
        var cached = paths.get(glyph);
        if (cached != null) {
            return cached;
        }
        var path = font.path(glyph);
        if (paths.size() < 4096) {
            paths.put(glyph, path);
        }
        return path;
    }
}
