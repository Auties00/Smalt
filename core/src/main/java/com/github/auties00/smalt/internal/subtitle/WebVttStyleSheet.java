package com.github.auties00.smalt.internal.subtitle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Parses the CSS of WebVTT {@code STYLE} blocks and applies its {@code ::cue} rules to the nodes of a cue
 * (W3C WebVTT, 7.4, "CSS extensions").
 *
 * <p>A rule applies when its selector is {@code ::cue}, which matches the whole cue, or
 * {@code ::cue(selector)}, which matches the nodes of the cue text the selector selects: the {@code c},
 * {@code i}, {@code b}, {@code u}, {@code ruby}, {@code rt}, {@code v} and {@code lang} elements by type
 * selector or {@code *}, their classes ({@code .loud}), the voice of a {@code v} element and the language of a
 * {@code lang} element as the {@code voice} and {@code lang} attributes ({@code [voice="Anna"]}, with the
 * {@code =}, {@code ~=}, {@code |=}, {@code ^=}, {@code $=} and {@code *=} operators), the language a node is in
 * ({@code :lang(en)}), and the cue identifier, which is the ID of the cue's root ({@code #intro}, CSS escapes
 * resolved), combined with the descendant, child, next-sibling ({@code +}) and subsequent-sibling ({@code ~})
 * combinators, siblings being the elements of one parent (the text between tags is not one). The {@code :past}
 * and {@code :future} pseudo-classes match the nodes before and after the playback time (W3C WebVTT, 7.4): a
 * node is in the past when a timestamp tag after it holds an earlier time, in the future when a timestamp tag
 * before it holds a later one; the text between tags is a node they match too, so {@code ::cue(:past)} styles
 * the karaoke words already spoken; without a playback time they match nothing. A rule with any other
 * pseudo-class or an invalid selector in its list is dropped, as CSS drops it, and so are at-rules.
 *
 * <p>The properties applied are those a text cue keeps: {@code color}, {@code background-color} and the color
 * of {@code background}, {@code font-weight} (bold from 600 or {@code bold}), {@code font-style}
 * ({@code italic} and {@code oblique}), {@code text-decoration} and {@code text-decoration-line}
 * ({@code underline}, {@code line-through}, {@code none}), {@code font-family} (its first family),
 * {@code font-size} in {@code vh}, {@code em} or percent (of the 5vh default size, or of the size the node
 * inherits), the {@code font} shorthand, {@code visibility} ({@code hidden} and {@code collapse} keep the text's
 * place but draw nothing), {@code opacity} (a number or percentage scaling the alpha of the text and
 * background colors of the node and the nodes it holds) and {@code text-shadow} (its first shadow, lengths in
 * {@code px} of a frame {@link StyledText#REFERENCE_HEIGHT} pixels high, {@code vh} or {@code em}; the text color
 * when it names none). Rules apply in the CSS cascade order (important
 * declarations last, then by specificity, then in source order) and every property is inherited by the nested
 * nodes, which gives the decorations the look CSS gives them. At most {@value #MAX_RULES} rules are kept and
 * selectors chain at most {@value #MAX_COMPOUNDS} compound selectors. Colors are the CSS hexadecimal,
 * {@code rgb()}, {@code rgba()}, {@code transparent} and named colors.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class WebVttStyleSheet {
    /**
     * A style sheet without rules.
     */
    public static final WebVttStyleSheet EMPTY = new WebVttStyleSheet(List.of());

    /**
     * The size of cue text, 5 percent of the viewport height (W3C WebVTT, 7.4), in reference pixels.
     */
    private static final double DEFAULT_SIZE = 0.05 * StyledText.REFERENCE_HEIGHT;

    /**
     * The named colors of CSS (CSS Color Module Level 4, 6.1), opaque.
     */
    private static final Map<String, Long> NAMED_COLORS = Map.ofEntries(
            Map.entry("aliceblue", 0xFFF0F8FFL), Map.entry("antiquewhite", 0xFFFAEBD7L),
            Map.entry("aqua", 0xFF00FFFFL), Map.entry("aquamarine", 0xFF7FFFD4L), Map.entry("azure", 0xFFF0FFFFL),
            Map.entry("beige", 0xFFF5F5DCL), Map.entry("bisque", 0xFFFFE4C4L), Map.entry("black", 0xFF000000L),
            Map.entry("blanchedalmond", 0xFFFFEBCDL), Map.entry("blue", 0xFF0000FFL),
            Map.entry("blueviolet", 0xFF8A2BE2L), Map.entry("brown", 0xFFA52A2AL),
            Map.entry("burlywood", 0xFFDEB887L), Map.entry("cadetblue", 0xFF5F9EA0L),
            Map.entry("chartreuse", 0xFF7FFF00L), Map.entry("chocolate", 0xFFD2691EL),
            Map.entry("coral", 0xFFFF7F50L), Map.entry("cornflowerblue", 0xFF6495EDL),
            Map.entry("cornsilk", 0xFFFFF8DCL), Map.entry("crimson", 0xFFDC143CL), Map.entry("cyan", 0xFF00FFFFL),
            Map.entry("darkblue", 0xFF00008BL), Map.entry("darkcyan", 0xFF008B8BL),
            Map.entry("darkgoldenrod", 0xFFB8860BL), Map.entry("darkgray", 0xFFA9A9A9L),
            Map.entry("darkgreen", 0xFF006400L), Map.entry("darkgrey", 0xFFA9A9A9L),
            Map.entry("darkkhaki", 0xFFBDB76BL), Map.entry("darkmagenta", 0xFF8B008BL),
            Map.entry("darkolivegreen", 0xFF556B2FL), Map.entry("darkorange", 0xFFFF8C00L),
            Map.entry("darkorchid", 0xFF9932CCL), Map.entry("darkred", 0xFF8B0000L),
            Map.entry("darksalmon", 0xFFE9967AL), Map.entry("darkseagreen", 0xFF8FBC8FL),
            Map.entry("darkslateblue", 0xFF483D8BL), Map.entry("darkslategray", 0xFF2F4F4FL),
            Map.entry("darkslategrey", 0xFF2F4F4FL), Map.entry("darkturquoise", 0xFF00CED1L),
            Map.entry("darkviolet", 0xFF9400D3L), Map.entry("deeppink", 0xFFFF1493L),
            Map.entry("deepskyblue", 0xFF00BFFFL), Map.entry("dimgray", 0xFF696969L),
            Map.entry("dimgrey", 0xFF696969L), Map.entry("dodgerblue", 0xFF1E90FFL),
            Map.entry("firebrick", 0xFFB22222L), Map.entry("floralwhite", 0xFFFFFAF0L),
            Map.entry("forestgreen", 0xFF228B22L), Map.entry("fuchsia", 0xFFFF00FFL),
            Map.entry("gainsboro", 0xFFDCDCDCL), Map.entry("ghostwhite", 0xFFF8F8FFL), Map.entry("gold", 0xFFFFD700L),
            Map.entry("goldenrod", 0xFFDAA520L), Map.entry("gray", 0xFF808080L), Map.entry("green", 0xFF008000L),
            Map.entry("greenyellow", 0xFFADFF2FL), Map.entry("grey", 0xFF808080L), Map.entry("honeydew", 0xFFF0FFF0L),
            Map.entry("hotpink", 0xFFFF69B4L), Map.entry("indianred", 0xFFCD5C5CL), Map.entry("indigo", 0xFF4B0082L),
            Map.entry("ivory", 0xFFFFFFF0L), Map.entry("khaki", 0xFFF0E68CL), Map.entry("lavender", 0xFFE6E6FAL),
            Map.entry("lavenderblush", 0xFFFFF0F5L), Map.entry("lawngreen", 0xFF7CFC00L),
            Map.entry("lemonchiffon", 0xFFFFFACDL), Map.entry("lightblue", 0xFFADD8E6L),
            Map.entry("lightcoral", 0xFFF08080L), Map.entry("lightcyan", 0xFFE0FFFFL),
            Map.entry("lightgoldenrodyellow", 0xFFFAFAD2L), Map.entry("lightgray", 0xFFD3D3D3L),
            Map.entry("lightgreen", 0xFF90EE90L), Map.entry("lightgrey", 0xFFD3D3D3L),
            Map.entry("lightpink", 0xFFFFB6C1L), Map.entry("lightsalmon", 0xFFFFA07AL),
            Map.entry("lightseagreen", 0xFF20B2AAL), Map.entry("lightskyblue", 0xFF87CEFAL),
            Map.entry("lightslategray", 0xFF778899L), Map.entry("lightslategrey", 0xFF778899L),
            Map.entry("lightsteelblue", 0xFFB0C4DEL), Map.entry("lightyellow", 0xFFFFFFE0L),
            Map.entry("lime", 0xFF00FF00L), Map.entry("limegreen", 0xFF32CD32L), Map.entry("linen", 0xFFFAF0E6L),
            Map.entry("magenta", 0xFFFF00FFL), Map.entry("maroon", 0xFF800000L),
            Map.entry("mediumaquamarine", 0xFF66CDAAL), Map.entry("mediumblue", 0xFF0000CDL),
            Map.entry("mediumorchid", 0xFFBA55D3L), Map.entry("mediumpurple", 0xFF9370DBL),
            Map.entry("mediumseagreen", 0xFF3CB371L), Map.entry("mediumslateblue", 0xFF7B68EEL),
            Map.entry("mediumspringgreen", 0xFF00FA9AL), Map.entry("mediumturquoise", 0xFF48D1CCL),
            Map.entry("mediumvioletred", 0xFFC71585L), Map.entry("midnightblue", 0xFF191970L),
            Map.entry("mintcream", 0xFFF5FFFAL), Map.entry("mistyrose", 0xFFFFE4E1L),
            Map.entry("moccasin", 0xFFFFE4B5L), Map.entry("navajowhite", 0xFFFFDEADL), Map.entry("navy", 0xFF000080L),
            Map.entry("oldlace", 0xFFFDF5E6L), Map.entry("olive", 0xFF808000L), Map.entry("olivedrab", 0xFF6B8E23L),
            Map.entry("orange", 0xFFFFA500L), Map.entry("orangered", 0xFFFF4500L), Map.entry("orchid", 0xFFDA70D6L),
            Map.entry("palegoldenrod", 0xFFEEE8AAL), Map.entry("palegreen", 0xFF98FB98L),
            Map.entry("paleturquoise", 0xFFAFEEEEL), Map.entry("palevioletred", 0xFFDB7093L),
            Map.entry("papayawhip", 0xFFFFEFD5L), Map.entry("peachpuff", 0xFFFFDAB9L), Map.entry("peru", 0xFFCD853FL),
            Map.entry("pink", 0xFFFFC0CBL), Map.entry("plum", 0xFFDDA0DDL), Map.entry("powderblue", 0xFFB0E0E6L),
            Map.entry("purple", 0xFF800080L), Map.entry("rebeccapurple", 0xFF663399L), Map.entry("red", 0xFFFF0000L),
            Map.entry("rosybrown", 0xFFBC8F8FL), Map.entry("royalblue", 0xFF4169E1L),
            Map.entry("saddlebrown", 0xFF8B4513L), Map.entry("salmon", 0xFFFA8072L),
            Map.entry("sandybrown", 0xFFF4A460L), Map.entry("seagreen", 0xFF2E8B57L),
            Map.entry("seashell", 0xFFFFF5EEL), Map.entry("sienna", 0xFFA0522DL), Map.entry("silver", 0xFFC0C0C0L),
            Map.entry("skyblue", 0xFF87CEEBL), Map.entry("slateblue", 0xFF6A5ACDL),
            Map.entry("slategray", 0xFF708090L), Map.entry("slategrey", 0xFF708090L), Map.entry("snow", 0xFFFFFAFAL),
            Map.entry("springgreen", 0xFF00FF7FL), Map.entry("steelblue", 0xFF4682B4L), Map.entry("tan", 0xFFD2B48CL),
            Map.entry("teal", 0xFF008080L), Map.entry("thistle", 0xFFD8BFD8L), Map.entry("tomato", 0xFFFF6347L),
            Map.entry("turquoise", 0xFF40E0D0L), Map.entry("violet", 0xFFEE82EEL), Map.entry("wheat", 0xFFF5DEB3L),
            Map.entry("white", 0xFFFFFFFFL), Map.entry("whitesmoke", 0xFFF5F5F5L), Map.entry("yellow", 0xFFFFFF00L),
            Map.entry("yellowgreen", 0xFF9ACD32L));

    /**
     * The most compound selectors a selector may chain; longer ones are dropped.
     */
    private static final int MAX_COMPOUNDS = 32;

    /**
     * The most rules kept; the rules after them are ignored, which bounds the work of styling each node.
     */
    private static final int MAX_RULES = 1024;

    /**
     * The rules in source order.
     */
    private final List<Rule> rules;

    /**
     * The index of the first step of each rule in the step arrays of a {@link Match}, and their total at the end.
     */
    private final int[] offsets;

    /**
     * Constructs a style sheet.
     *
     * @param rules the rules in source order
     */
    private WebVttStyleSheet(List<Rule> rules) {
        this.rules = rules;
        this.offsets = new int[rules.size() + 1];
        for (var index = 0; index < rules.size(); index++) {
            offsets[index + 1] = offsets[index] + rules.get(index).compounds().size();
        }
    }

    /**
     * Holds a node of a cue, as selectors see it.
     *
     * @param name the element name ({@code c}, {@code i}, {@code b}, {@code u}, {@code ruby}, {@code rt},
     * {@code v} or {@code lang}), empty for the cue's root
     * @param classes the classes of the start tag
     * @param annotation the annotation of the start tag: the voice of a {@code v} element, the language of a
     * {@code lang} element, empty otherwise
     * @param time {@link #PAST}, {@link #FUTURE} or 0, the node's place relative to the playback time
     * @param text whether the node is the text between tags, which only {@code :past} and {@code :future}
     * selectors select
     */
    public record Node(String name, List<String> classes, String annotation, int time, boolean text) {
        /**
         * The node is in the past.
         */
        public static final int PAST = 1;

        /**
         * The node is in the future.
         */
        public static final int FUTURE = 2;

        /**
         * Creates an element node with no place relative to the playback time.
         *
         * @param name the element name, empty for the cue's root
         * @param classes the classes of the start tag
         * @param annotation the annotation of the start tag
         */
        public Node(String name, List<String> classes, String annotation) {
            this(name, classes, annotation, 0, false);
        }
    }

    /**
     * Holds what the cascade knows of a node: the selector steps it and its ancestors match, its language and
     * its format.
     */
    public static final class Match {
        /**
         * For each step of each rule, whether this node matches the selector's prefix ending with that compound.
         */
        private final boolean[] self;

        /**
         * For each step of each rule, whether this node or one of its ancestors matches that prefix.
         */
        private final boolean[] any;

        /**
         * For each step of each rule, whether this node or one of its preceding siblings matches that prefix.
         */
        private final boolean[] siblings;

        /**
         * The language of the node.
         */
        private final String language;

        /**
         * Constructs a match.
         *
         * @param self the steps the node matches
         * @param any the steps the node or an ancestor matches
         * @param siblings the steps the node or a preceding sibling matches
         * @param language the language of the node
         */
        private Match(boolean[] self, boolean[] any, boolean[] siblings, String language) {
            this.self = self;
            this.any = any;
            this.siblings = siblings;
            this.language = language;
        }
    }

    /**
     * A declaration.
     *
     * @param property the lowercase property name
     * @param value the value without {@code !important}
     * @param important whether the declaration is important
     */
    private record Declaration(String property, String value, boolean important) {
    }

    /**
     * A declaration with the precedence of its rule.
     *
     * @param declaration the property and value declared
     * @param specificity the specificity of the rule's selector
     * @param order the source position of the rule
     */
    private record Cascaded(Declaration declaration, int specificity, int order) {
    }

    /**
     * A rule with one selector.
     *
     * @param compounds the compound selectors from the outermost to the node styled; empty for {@code ::cue}
     * @param combinators for each compound but the first, how it relates to the previous one: {@link #DESCENDANT},
     * {@link #CHILD}, {@link #NEXT_SIBLING} or {@link #SUBSEQUENT_SIBLING}
     * @param specificity the specificity of the selector
     * @param order the source position
     * @param declarations the declarations of the rule, in source order
     */
    private record Rule(List<Compound> compounds, int[] combinators, int specificity, int order,
                        List<Declaration> declarations) {
    }

    /**
     * The combinators between two compound selectors.
     */
    private static final int DESCENDANT = 0;
    private static final int CHILD = 1;
    private static final int NEXT_SIBLING = 2;
    private static final int SUBSEQUENT_SIBLING = 3;

    /**
     * A compound selector.
     *
     * @param type the element name, or {@code null} for any
     * @param classes the classes required
     * @param id the ID required, or {@code null}
     * @param attributes the attribute conditions
     * @param languages the {@code :lang()} ranges
     * @param time {@link Node#PAST} or {@link Node#FUTURE} for a {@code :past} or {@code :future} compound,
     * 0 otherwise
     * @param never whether the compound selects nothing: it has two different IDs, or both {@code :past} and
     * {@code :future}
     */
    private record Compound(String type, List<String> classes, String id, List<Attribute> attributes,
                            List<String> languages, int time, boolean never) {
    }

    /**
     * An attribute condition.
     *
     * @param name the attribute name
     * @param operator the operator, empty for presence
     * @param value the value compared
     */
    private record Attribute(String name, String operator, String value) {
    }

    /**
     * Parses style sheets.
     *
     * @param sheets the CSS of the {@code STYLE} blocks, in file order
     * @return the style sheet
     */
    public static WebVttStyleSheet parse(List<String> sheets) {
        var rules = new ArrayList<Rule>();
        for (var sheet : sheets) {
            parseSheet(withoutComments(sheet), rules);
        }
        return rules.isEmpty() ? EMPTY : new WebVttStyleSheet(List.copyOf(rules));
    }

    /**
     * {@return whether the style sheet has no rule}
     */
    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /**
     * Matches a node against the selectors.
     *
     * @param node the cue text node to match
     * @param parent the match of the parent node, or {@code null} for the cue's root
     * @param identifier the cue identifier
     * @return the match of the node
     */
    public Match match(Node node, Match parent, String identifier) {
        return match(node, parent, null, identifier);
    }

    /**
     * Matches a node that follows sibling elements against the selectors.
     *
     * @param node the cue text node to match
     * @param parent the match of the parent node, or {@code null} for the cue's root
     * @param previous the match of the element before the node in its parent, or {@code null} for none
     * @param identifier the cue identifier
     * @return the match of the node
     */
    public Match match(Node node, Match parent, Match previous, String identifier) {
        var language = parent == null ? "" : node.name().equals("lang") ? node.annotation() : parent.language;
        var self = new boolean[offsets[rules.size()]];
        var any = new boolean[self.length];
        var siblings = new boolean[self.length];
        for (var index = 0; index < rules.size(); index++) {
            var rule = rules.get(index);
            var first = offsets[index];
            for (var step = 0; step < rule.compounds().size(); step++) {
                var at = first + step;
                var related = step == 0 || switch (rule.combinators()[step]) {
                    case CHILD -> parent != null && parent.self[at - 1];
                    case NEXT_SIBLING -> previous != null && previous.self[at - 1];
                    case SUBSEQUENT_SIBLING -> previous != null && previous.siblings[at - 1];
                    default -> parent != null && parent.any[at - 1];
                };
                self[at] = related && matches(rule.compounds().get(step), node, parent == null, language,
                        identifier);
                any[at] = self[at] || parent != null && parent.any[at];
                siblings[at] = self[at] || previous != null && previous.siblings[at];
            }
        }
        return new Match(self, any, siblings, language);
    }

    /**
     * Applies the rules that select a node to the format it inherits.
     *
     * @param format the format the node inherits, with the styles of its own element
     * @param match the match of the node
     * @param root whether the node is the cue's root, which {@code ::cue} selects
     * @return the format of the node
     */
    public StyledText.Run apply(StyledText.Run format, Match match, boolean root) {
        var cascade = new ArrayList<Cascaded>();
        for (var index = 0; index < rules.size(); index++) {
            var rule = rules.get(index);
            var count = rule.compounds().size();
            if (count == 0 ? root : match.self[offsets[index] + count - 1]) {
                for (var declaration : rule.declarations()) {
                    cascade.add(new Cascaded(declaration, rule.specificity(), rule.order()));
                }
            }
        }
        if (cascade.isEmpty()) {
            return format;
        }
        cascade.sort(Comparator.comparingInt((Cascaded entry) -> entry.declaration().important() ? 1 : 0)
                .thenComparingInt(Cascaded::specificity).thenComparingInt(Cascaded::order));
        var inheritedOpacity = StyledText.opacity(format.style());
        var result = format;
        for (var entry : cascade) {
            result = declare(result, entry.declaration(), inheritedOpacity);
        }
        return result;
    }

    /**
     * Returns whether a compound selector matches a node.
     */
    private static boolean matches(Compound compound, Node node, boolean root, String language, String identifier) {
        if (compound.never() || compound.time() != 0 && compound.time() != node.time()) {
            return false;
        }
        if (node.text() && (compound.time() == 0 || compound.type() != null || compound.id() != null
                || !compound.classes().isEmpty() || !compound.attributes().isEmpty())) {
            return false;
        }
        if (compound.type() != null && (root || !compound.type().equals(node.name()))) {
            return false;
        }
        if (compound.id() != null && (!root || !compound.id().equals(identifier))) {
            return false;
        }
        if (!node.classes().containsAll(compound.classes())) {
            return false;
        }
        for (var attribute : compound.attributes()) {
            var name = attribute.name();
            var present = !root && (name.equals("voice") && node.name().equals("v")
                    || name.equals("lang") && node.name().equals("lang"));
            if (!present || !compare(attribute, node.annotation())) {
                return false;
            }
        }
        for (var range : compound.languages()) {
            var lower = language.toLowerCase(Locale.ROOT);
            var wanted = range.toLowerCase(Locale.ROOT);
            if (!lower.equals(wanted) && !lower.startsWith(wanted + "-")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Compares an attribute value.
     */
    private static boolean compare(Attribute attribute, String value) {
        var wanted = attribute.value();
        return switch (attribute.operator()) {
            case "" -> true;
            case "=" -> value.equals(wanted);
            case "~=" -> !wanted.isEmpty() && List.of(value.split("[ \t\n\f\r]+")).contains(wanted);
            case "|=" -> value.equals(wanted) || value.startsWith(wanted + "-");
            case "^=" -> !wanted.isEmpty() && value.startsWith(wanted);
            case "$=" -> !wanted.isEmpty() && value.endsWith(wanted);
            default -> !wanted.isEmpty() && value.contains(wanted);
        };
    }

    /**
     * Applies one declaration to a format.
     *
     * @param inheritedOpacity the opacity of the node's parent, which the node's own opacity multiplies
     */
    private static StyledText.Run declare(StyledText.Run format, Declaration declaration, double inheritedOpacity) {
        var value = declaration.value();
        var lower = value.toLowerCase(Locale.ROOT);
        var style = format.style();
        var color = format.color();
        var background = format.background();
        var font = format.font();
        var size = format.size();
        var shadow = format.shadow();
        switch (declaration.property()) {
            case "color" -> {
                var parsed = color(lower);
                color = parsed != StyledText.NO_COLOR ? parsed : color;
            }
            case "background-color" -> background = isBackground(lower) ? background(lower) : background;
            case "background" -> {
                for (var part : tokens(lower)) {
                    if (isBackground(part)) {
                        background = background(part);
                        break;
                    }
                }
            }
            case "font-weight" -> style = weight(lower, style);
            case "font-style" -> style = fontStyle(lower, style);
            case "text-decoration", "text-decoration-line" -> style = decoration(lower, style);
            case "font-family" -> font = family(value, font);
            case "font-size" -> size = size(lower, size);
            case "text-shadow" -> shadow = shadow(lower, size, shadow);
            case "opacity" -> {
                var parsed = opacity(lower);
                style = Double.isNaN(parsed) ? style : StyledText.withOpacity(style, inheritedOpacity * parsed);
            }
            case "visibility" -> style = switch (lower) {
                case "hidden", "collapse" -> style | StyledText.HIDDEN;
                case "visible" -> style & ~StyledText.HIDDEN;
                default -> style;
            };
            case "font" -> {
                var parts = tokens(value);
                var at = 0;
                var shorthandStyle = style & ~(StyledText.BOLD | StyledText.ITALIC);
                while (at < parts.size() && Double.isNaN(size(fontSize(parts.get(at)), Double.NaN))) {
                    var part = parts.get(at).toLowerCase(Locale.ROOT);
                    shorthandStyle = fontStyle(part, weight(part, shorthandStyle));
                    at++;
                }
                if (at + 1 < parts.size()) {
                    style = shorthandStyle;
                    size = size(fontSize(parts.get(at)), size);
                    font = family(String.join(" ", parts.subList(at + 1, parts.size())), font);
                }
            }
            default -> {
            }
        }
        return new StyledText.Run("", style, color, background, font, size, format.karaoke(), format.outline(),
                shadow);
    }

    /**
     * Parses a {@code text-shadow} value: {@code none}, or comma-separated shadows of a horizontal and a vertical
     * offset, an optional blur radius and an optional color before or after them; the first shadow is kept.
     *
     * @param value the lowercase value
     * @param size the font size of the node, which {@code em} lengths count from, or {@code NaN} for the default
     * @param inherited the shadow the node inherits, kept when the value is not understood
     * @return the shadow
     */
    private static StyledText.Shadow shadow(String value, double size, StyledText.Shadow inherited) {
        if (value.strip().equals("none")) {
            return StyledText.Shadow.NONE;
        }
        var parts = new ArrayList<>(tokens(value.split(",(?![^(]*\\))", 2)[0]));
        var shadowColor = StyledText.NO_COLOR;
        if (!parts.isEmpty() && Double.isNaN(length(parts.getFirst(), size))) {
            shadowColor = color(parts.removeFirst());
            if (shadowColor == StyledText.NO_COLOR) {
                return inherited;
            }
        } else if (!parts.isEmpty() && Double.isNaN(length(parts.getLast(), size))) {
            shadowColor = color(parts.removeLast());
            if (shadowColor == StyledText.NO_COLOR) {
                return inherited;
            }
        }
        if (parts.size() < 2 || parts.size() > 3) {
            return inherited;
        }
        var x = length(parts.get(0), size);
        var y = length(parts.get(1), size);
        var blur = parts.size() == 3 ? length(parts.get(2), size) : 0;
        if (Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(blur) || blur < 0) {
            return inherited;
        }
        return new StyledText.Shadow(shadowColor, x, y, blur);
    }

    /**
     * Parses a CSS length of a text effect: a number of {@code px} of a frame {@link StyledText#REFERENCE_HEIGHT}
     * pixels high, of {@code vh}, or of {@code em} of the font size, or a unitless 0.
     *
     * @param value the lowercase value
     * @param size the font size, or {@code NaN} for the default
     * @return the length in reference pixels, or {@code NaN} when the value is not one
     */
    private static double length(String value, double size) {
        if (value.equals("0")) {
            return 0;
        }
        var unit = value.length() > 2 ? value.substring(value.length() - 2) : "";
        var number = value.substring(0, value.length() - unit.length());
        if (!number.matches("-?[0-9]*\\.?[0-9]+")) {
            return Double.NaN;
        }
        var parsed = Double.parseDouble(number);
        var result = switch (unit) {
            case "px" -> parsed;
            case "vh" -> parsed / 100 * StyledText.REFERENCE_HEIGHT;
            case "em" -> parsed * (Double.isNaN(size) ? DEFAULT_SIZE : size);
            default -> Double.NaN;
        };
        return Math.abs(result) < 100_000 ? result : Double.NaN;
    }

    /**
     * Parses an opacity: a number or a percentage, clamped to 0 to 1.
     *
     * @param value the lowercase value
     * @return the opacity, or {@code NaN} when the value is not one
     */
    private static double opacity(String value) {
        var text = value.strip();
        var percent = text.endsWith("%");
        if (percent) {
            text = text.substring(0, text.length() - 1);
        }
        if (!text.matches("[+-]?([0-9]+(\\.[0-9]*)?|\\.[0-9]+)")) {
            return Double.NaN;
        }
        var number = Double.parseDouble(text) / (percent ? 100 : 1);
        return Math.clamp(number, 0, 1);
    }

    /**
     * Returns whether a value is a background color or {@code none}.
     *
     * @param value the lowercase value
     * @return {@code true} when {@link #background(String)} reads it
     */
    private static boolean isBackground(String value) {
        return value.equals("none") || color(value) != StyledText.NO_COLOR;
    }

    /**
     * Returns the size of a {@code font} shorthand part, without the line height after a slash.
     *
     * @param part one space-separated part of the shorthand
     * @return the lowercase size
     */
    private static String fontSize(String part) {
        var slash = part.indexOf('/');
        return (slash < 0 ? part : part.substring(0, slash)).toLowerCase(Locale.ROOT);
    }

    /**
     * Parses a background color.
     *
     * @param value the lowercase value, a color or {@code none}
     * @return the color, {@link StyledText#NO_COLOR} for {@code none} and fully transparent colors
     */
    private static long background(String value) {
        var parsed = value.equals("none") ? StyledText.NO_COLOR : color(value);
        return parsed == StyledText.NO_COLOR || (parsed >>> 24) == 0 ? StyledText.NO_COLOR : parsed;
    }

    /**
     * Applies a {@code font-weight} value.
     */
    private static int weight(String value, int style) {
        return switch (value) {
            case "bold", "bolder" -> style | StyledText.BOLD;
            case "normal", "lighter" -> style & ~StyledText.BOLD;
            default -> {
                if (!value.matches("[0-9]+")) {
                    yield style;
                }
                var number = value.length() > 4 ? 1000 : Integer.parseInt(value);
                yield number >= 600 ? style | StyledText.BOLD : style & ~StyledText.BOLD;
            }
        };
    }

    /**
     * Applies a {@code font-style} value.
     */
    private static int fontStyle(String value, int style) {
        if (value.equals("italic") || value.startsWith("oblique")) {
            return style | StyledText.ITALIC;
        }
        return value.equals("normal") ? style & ~StyledText.ITALIC : style;
    }

    /**
     * Applies a {@code text-decoration} value.
     */
    private static int decoration(String value, int style) {
        var parts = tokens(value);
        if (parts.contains("none")) {
            return style & ~(StyledText.UNDERLINE | StyledText.STRIKEOUT);
        }
        var underline = parts.contains("underline");
        var strike = parts.contains("line-through");
        if (!underline && !strike) {
            return style;
        }
        var result = style & ~(StyledText.UNDERLINE | StyledText.STRIKEOUT);
        return result | (underline ? StyledText.UNDERLINE : 0) | (strike ? StyledText.STRIKEOUT : 0);
    }

    /**
     * Returns the first family of a {@code font-family} value.
     */
    private static String family(String value, String fallback) {
        var comma = value.indexOf(',');
        var first = (comma < 0 ? value : value.substring(0, comma)).strip();
        if (first.length() >= 2 && (first.startsWith("\"") && first.endsWith("\"")
                || first.startsWith("'") && first.endsWith("'"))) {
            first = first.substring(1, first.length() - 1).strip();
        }
        var lower = first.toLowerCase(Locale.ROOT);
        if (first.isEmpty() || lower.equals("inherit") || lower.equals("initial") || lower.equals("unset")) {
            return fallback;
        }
        return first;
    }

    /**
     * Parses a {@code font-size} value.
     *
     * @param value the lowercase value
     * @param inherited the size inherited, in reference pixels, or {@code NaN} for the default
     * @return the size in reference pixels, {@code inherited} when the value is not a size in a supported unit
     */
    private static double size(String value, double inherited) {
        var base = Double.isNaN(inherited) ? DEFAULT_SIZE : inherited;
        var unit = value.endsWith("%") ? "%" : value.endsWith("vh") || value.endsWith("em") ? value.substring(
                value.length() - 2) : "";
        if (unit.isEmpty()) {
            return inherited;
        }
        var number = value.substring(0, value.length() - unit.length());
        if (!number.matches("[0-9]*\\.?[0-9]+")) {
            return inherited;
        }
        var parsed = Double.parseDouble(number);
        var result = switch (unit) {
            case "vh" -> parsed / 100 * StyledText.REFERENCE_HEIGHT;
            case "em" -> parsed * base;
            default -> parsed / 100 * base;
        };
        return result > 0 && result < 100_000 ? result : inherited;
    }

    /**
     * Parses a CSS color: hexadecimal, {@code rgb()} and {@code rgba()} with numbers or percentages and an alpha
     * from 0 to 1 or in percent, {@code transparent} or a named color.
     *
     * @param value the lowercase value
     * @return the color as {@code 0xAARRGGBB}, or {@link StyledText#NO_COLOR}
     */
    static long color(String value) {
        var text = value.strip();
        if (text.startsWith("rgb(") || text.startsWith("rgba(")) {
            if (!text.endsWith(")")) {
                return StyledText.NO_COLOR;
            }
            var parts = text.substring(text.indexOf('(') + 1, text.length() - 1).replace('/', ',').split("[,\\s]+");
            var list = List.of(parts).stream().filter(part -> !part.isEmpty()).toList();
            if (list.size() != 3 && list.size() != 4) {
                return StyledText.NO_COLOR;
            }
            var color = 0L;
            for (var index = 0; index < 3; index++) {
                var component = component(list.get(index), 255);
                if (component < 0) {
                    return StyledText.NO_COLOR;
                }
                color |= (long) component << (16 - 8 * index);
            }
            var alpha = list.size() == 4 ? component(list.get(3), 1) : 255;
            return alpha < 0 ? StyledText.NO_COLOR : (long) alpha << 24 | color;
        }
        if (text.equals("transparent")) {
            return 0;
        }
        if (text.startsWith("#")) {
            return SubtitleColors.parseCss(text);
        }
        return NAMED_COLORS.getOrDefault(text, StyledText.NO_COLOR);
    }

    /**
     * Parses a color component.
     *
     * @param text the component: a number from 0 to {@code scale} or a percentage
     * @param scale the value of a full component, 255 for a channel and 1 for an alpha
     * @return the component from 0 to 255, or {@code -1} when it is not a number
     */
    private static int component(String text, double scale) {
        var percent = text.endsWith("%");
        var number = percent ? text.substring(0, text.length() - 1) : text;
        if (!number.matches("[0-9]*\\.?[0-9]+")) {
            return -1;
        }
        var fraction = Double.parseDouble(number) / (percent ? 100 : scale);
        return (int) Math.round(Math.clamp(fraction, 0, 1) * 255);
    }

    /**
     * Splits a value at whitespace outside quotes and parentheses.
     */
    private static List<String> tokens(String value) {
        var result = new ArrayList<String>();
        var current = new StringBuilder();
        var depth = 0;
        var quote = 0;
        for (var index = 0; index < value.length(); index++) {
            var character = value.charAt(index);
            if (quote != 0) {
                quote = character == quote ? 0 : quote;
            } else if (character == '"' || character == '\'') {
                quote = character;
            } else if (character == '(') {
                depth++;
            } else if (character == ')') {
                depth = Math.max(0, depth - 1);
            } else if (depth == 0 && Character.isWhitespace(character)) {
                if (!current.isEmpty()) {
                    result.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(character);
        }
        if (!current.isEmpty()) {
            result.add(current.toString());
        }
        return result;
    }

    /**
     * Removes the comments of a style sheet, keeping strings.
     */
    private static String withoutComments(String sheet) {
        var result = new StringBuilder(sheet.length());
        var quote = 0;
        for (var index = 0; index < sheet.length(); index++) {
            var character = sheet.charAt(index);
            if (quote != 0) {
                if (character == '\\' && index + 1 < sheet.length()) {
                    result.append(character).append(sheet.charAt(++index));
                    continue;
                }
                quote = character == quote ? 0 : quote;
            } else if (character == '"' || character == '\'') {
                quote = character;
            } else if (character == '/' && index + 1 < sheet.length() && sheet.charAt(index + 1) == '*') {
                var end = sheet.indexOf("*/", index + 2);
                index = end < 0 ? sheet.length() : end + 1;
                result.append(' ');
                continue;
            }
            result.append(character);
        }
        return result.toString();
    }

    /**
     * Parses the rules of a style sheet without comments.
     */
    private static void parseSheet(String sheet, List<Rule> rules) {
        var index = 0;
        while (index < sheet.length() && rules.size() < MAX_RULES) {
            var stop = find(sheet, index, '{', ';');
            if (stop >= 0 && sheet.charAt(stop) == ';' && sheet.substring(index, stop).strip().startsWith("@")) {
                index = stop + 1;
                continue;
            }
            var open = stop < 0 || sheet.charAt(stop) == '{' ? stop : find(sheet, stop, '{', '{');
            if (open < 0) {
                return;
            }
            var prelude = sheet.substring(index, open).strip();
            var close = blockEnd(sheet, open);
            var body = sheet.substring(open + 1, close);
            index = Math.min(sheet.length(), close + 1);
            if (prelude.startsWith("@")) {
                continue;
            }
            var selectors = new ArrayList<Rule>();
            var valid = true;
            for (var text : split(prelude, ',')) {
                var rule = selector(text.strip());
                if (rule == null) {
                    valid = false;
                    break;
                }
                selectors.add(rule);
            }
            if (!valid || selectors.isEmpty()) {
                continue;
            }
            var declarations = declarations(body);
            if (declarations.isEmpty()) {
                continue;
            }
            for (var selector : selectors) {
                rules.add(new Rule(selector.compounds(), selector.combinators(), selector.specificity(), rules.size(),
                        declarations));
            }
        }
    }

    /**
     * Returns the index of the first of two characters outside strings and nested brackets, or {@code -1}.
     */
    private static int find(String text, int from, char wanted, char other) {
        var quote = 0;
        var depth = 0;
        for (var index = from; index < text.length(); index++) {
            var character = text.charAt(index);
            if (quote != 0) {
                if (character == '\\') {
                    index++;
                } else if (character == quote) {
                    quote = 0;
                }
            } else if (character == '"' || character == '\'') {
                quote = character;
            } else if ((character == wanted || character == other) && depth == 0) {
                return index;
            } else if (character == '(' || character == '[') {
                depth++;
            } else if (character == ')' || character == ']') {
                depth = Math.max(0, depth - 1);
            }
        }
        return -1;
    }

    /**
     * Returns the index of the brace that closes a block, or the length of the text.
     */
    private static int blockEnd(String text, int open) {
        var depth = 0;
        var quote = 0;
        for (var index = open; index < text.length(); index++) {
            var character = text.charAt(index);
            if (quote != 0) {
                if (character == '\\') {
                    index++;
                } else if (character == quote) {
                    quote = 0;
                }
            } else if (character == '"' || character == '\'') {
                quote = character;
            } else if (character == '{') {
                depth++;
            } else if (character == '}' && --depth == 0) {
                return index;
            }
        }
        return text.length();
    }

    /**
     * Splits a text at a separator outside strings and brackets.
     */
    private static List<String> split(String text, char separator) {
        var result = new ArrayList<String>();
        var from = 0;
        while (true) {
            var at = find(text, from, separator, separator);
            if (at < 0) {
                result.add(text.substring(from));
                return result;
            }
            result.add(text.substring(from, at));
            from = at + 1;
        }
    }

    /**
     * Parses the declarations of a rule.
     */
    private static List<Declaration> declarations(String body) {
        var result = new ArrayList<Declaration>();
        for (var text : split(body, ';')) {
            var colon = text.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            var property = text.substring(0, colon).strip().toLowerCase(Locale.ROOT);
            var value = text.substring(colon + 1).strip();
            var important = false;
            var bang = value.lastIndexOf('!');
            if (bang >= 0 && value.substring(bang + 1).strip().equalsIgnoreCase("important")) {
                important = true;
                value = value.substring(0, bang).strip();
            }
            if (!property.isEmpty() && !value.isEmpty()) {
                result.add(new Declaration(property, value, important));
            }
        }
        return List.copyOf(result);
    }

    /**
     * Parses one selector of a rule's selector list.
     *
     * @param text the selector
     * @return a rule without declarations holding the selector, or {@code null} when it is not a valid
     * {@code ::cue} selector
     */
    private static Rule selector(String text) {
        if (!text.startsWith("::cue")) {
            return null;
        }
        var rest = text.substring("::cue".length());
        if (rest.isEmpty()) {
            return new Rule(List.of(), new int[0], 1, 0, List.of());
        }
        if (!rest.startsWith("(") || !rest.endsWith(")")) {
            return null;
        }
        var parser = new SelectorParser(rest.substring(1, rest.length() - 1));
        return parser.parse();
    }

    /**
     * Parses the argument of {@code ::cue()}.
     */
    private static final class SelectorParser {
        private final String text;

        private int position;

        private SelectorParser(String text) {
            this.text = text;
        }

        /**
         * Parses the complex selector.
         *
         * @return the rule holding it, or {@code null} when it is invalid
         */
        private Rule parse() {
            var compounds = new ArrayList<Compound>();
            var child = new ArrayList<Integer>();
            var specificity = 1;
            skipBlanks();
            var combinator = DESCENDANT;
            while (position < text.length()) {
                var compound = compound();
                if (compound == null || compounds.size() == MAX_COMPOUNDS) {
                    return null;
                }
                compounds.add(compound);
                child.add(combinator);
                specificity += (compound.id() != null ? 10000 : 0)
                        + 100 * (compound.classes().size() + compound.attributes().size()
                        + compound.languages().size() + (compound.time() != 0 ? 1 : 0))
                        + (compound.type() != null ? 1 : 0);
                var blank = skipBlanks();
                if (position >= text.length()) {
                    break;
                }
                var next = text.charAt(position);
                if (next == '>' || next == '+' || next == '~') {
                    position++;
                    skipBlanks();
                    combinator = next == '>' ? CHILD : next == '+' ? NEXT_SIBLING : SUBSEQUENT_SIBLING;
                } else if (!blank) {
                    return null;
                } else {
                    combinator = DESCENDANT;
                }
                if (position >= text.length()) {
                    return null;
                }
            }
            if (compounds.isEmpty()) {
                return null;
            }
            var combinators = new int[child.size()];
            for (var index = 0; index < combinators.length; index++) {
                combinators[index] = child.get(index);
            }
            return new Rule(List.copyOf(compounds), combinators, specificity, 0, List.of());
        }

        /**
         * Skips whitespace.
         *
         * @return whether any was skipped
         */
        private boolean skipBlanks() {
            var start = position;
            while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
                position++;
            }
            return position > start;
        }

        /**
         * Parses a compound selector.
         *
         * @return the compound, or {@code null} when it is invalid
         */
        private Compound compound() {
            String type = null;
            String id = null;
            var classes = new ArrayList<String>();
            var attributes = new ArrayList<Attribute>();
            var languages = new ArrayList<String>();
            var never = false;
            var time = 0;
            var any = false;
            if (position < text.length() && text.charAt(position) == '*') {
                position++;
                any = true;
            } else if (position < text.length() && isNameStart(text.charAt(position))) {
                type = identifier();
            }
            while (position < text.length()) {
                var character = text.charAt(position);
                if (character == '.') {
                    position++;
                    var name = identifier();
                    if (name.isEmpty()) {
                        return null;
                    }
                    classes.add(name);
                } else if (character == '#') {
                    position++;
                    var name = identifier();
                    if (name.isEmpty()) {
                        return null;
                    }
                    if (id != null && !id.equals(name)) {
                        // a node has one ID, so two different ones select nothing
                        never = true;
                    }
                    id = name;
                } else if (character == '[') {
                    var attribute = attribute();
                    if (attribute == null) {
                        return null;
                    }
                    attributes.add(attribute);
                } else if (character == ':') {
                    position++;
                    var name = identifier().toLowerCase(Locale.ROOT);
                    if (name.equals("past") || name.equals("future")) {
                        var value = name.equals("past") ? Node.PAST : Node.FUTURE;
                        never |= time != 0 && time != value;
                        time = value;
                    } else if (name.equals("lang") && position < text.length() && text.charAt(position) == '(') {
                        var close = text.indexOf(')', position);
                        if (close < 0) {
                            return null;
                        }
                        var range = unquote(text.substring(position + 1, close).strip());
                        if (range.isEmpty()) {
                            return null;
                        }
                        languages.add(range);
                        position = close + 1;
                    } else {
                        return null;
                    }
                } else {
                    break;
                }
            }
            if (type == null && !any && id == null && classes.isEmpty() && attributes.isEmpty()
                    && languages.isEmpty() && time == 0 && !never) {
                return null;
            }
            return new Compound(type, List.copyOf(classes), id, List.copyOf(attributes), List.copyOf(languages),
                    time, never);
        }

        /**
         * Parses an attribute selector at an opening bracket.
         *
         * @return the condition, or {@code null} when it is invalid
         */
        private Attribute attribute() {
            var close = find(text, position + 1, ']', ']');
            if (close < 0) {
                return null;
            }
            var inner = text.substring(position + 1, close).strip();
            position = close + 1;
            var operatorAt = -1;
            for (var index = 0; index < inner.length(); index++) {
                if (inner.charAt(index) == '=') {
                    operatorAt = index;
                    break;
                }
            }
            if (operatorAt < 0) {
                return inner.matches("[A-Za-z_][A-Za-z0-9_-]*") ? new Attribute(inner, "", "") : null;
            }
            var start = operatorAt > 0 && "~|^$*".indexOf(inner.charAt(operatorAt - 1)) >= 0 ? operatorAt - 1
                    : operatorAt;
            var name = inner.substring(0, start).strip();
            var operator = inner.substring(start, operatorAt + 1);
            var value = inner.substring(operatorAt + 1).strip();
            if (!name.matches("[A-Za-z_][A-Za-z0-9_-]*") || value.isEmpty()) {
                return null;
            }
            return new Attribute(name, operator, unquote(value));
        }

        /**
         * Parses a CSS identifier, resolving its escapes.
         *
         * @return the identifier, empty when there is none at the position
         */
        private String identifier() {
            var result = new StringBuilder();
            while (position < text.length()) {
                var character = text.charAt(position);
                if (character == '\\' && position + 1 < text.length()) {
                    position++;
                    var start = position;
                    while (position < text.length() && position - start < 6
                            && Character.digit(text.charAt(position), 16) >= 0) {
                        position++;
                    }
                    if (position > start) {
                        var codePoint = Integer.parseInt(text.substring(start, position), 16);
                        result.appendCodePoint(codePoint == 0 || codePoint > Character.MAX_CODE_POINT
                                || codePoint >= 0xD800 && codePoint <= 0xDFFF ? 0xFFFD : codePoint);
                        if (position < text.length() && Character.isWhitespace(text.charAt(position))) {
                            position++;
                        }
                    } else {
                        result.append(text.charAt(position++));
                    }
                } else if (isNameStart(character) || character == '-' || character >= '0' && character <= '9') {
                    result.append(character);
                    position++;
                } else {
                    break;
                }
            }
            return result.toString();
        }

        /**
         * Returns whether a character starts a CSS name.
         */
        private static boolean isNameStart(char character) {
            return character >= 'a' && character <= 'z' || character >= 'A' && character <= 'Z' || character == '_'
                    || character >= 0x80 || character == '\\';
        }

        /**
         * Removes the quotes around a string value.
         */
        private static String unquote(String value) {
            if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                    || value.startsWith("'") && value.endsWith("'"))) {
                return value.substring(1, value.length() - 1).replace("\\\"", "\"").replace("\\'", "'");
            }
            return value;
        }
    }
}
