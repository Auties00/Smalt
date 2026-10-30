package com.github.auties00.smalt.container.packaging;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Describes the content steering of a presentation: the pathways (content delivery networks, or other copies of the
 * files) it is served from, and the steering server that tells players which pathway to prefer while they play.
 *
 * <p>The HLS master playlist names the steering server and the default pathway in an
 * {@code EXT-X-CONTENT-STEERING} tag (rfc8216bis clause 4.4.6.6) and repeats its variant streams, I-frame streams and
 * rendition groups once per pathway, each variant and I-frame stream tagged with its {@code PATHWAY-ID} and every URI
 * prefixed with the pathway's base URI; with more than one pathway, each pathway has rendition groups of its own,
 * named after the group with a {@code -} and the pathway identifier. The DASH manifest lists one {@code BaseURL} per
 * pathway, its {@code serviceLocation} the pathway identifier, and a {@code ContentSteering} element (ISO/IEC 23009-1
 * and the DASH-IF content steering specification) naming the steering server and the default pathway. The files are
 * written once, through the {@link PackageOutput}; serving them on every pathway is up to the application, and so is
 * the steering manifest the server answers with.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param serverUri the URI of the steering server, absolute or relative to the master playlist and the manifest
 * @param pathways the pathways, the default one first; at least one, each identifier once
 * @param queryBeforeStart whether DASH players query the steering server before they start
 * ({@code queryBeforeStart}); HLS players load the steering manifest when they start anyway
 */
public record ContentSteering(String serverUri, List<Pathway> pathways, boolean queryBeforeStart) {
    /**
     * The characters of a pathway identifier (rfc8216bis clause 4.4.6.6).
     */
    private static final Pattern PATHWAY_ID = Pattern.compile("[A-Za-z0-9._-]+");

    /**
     * Describes one pathway.
     *
     * @param id the pathway identifier, letters, digits, dots, underscores and hyphens
     * @param baseUri the URI the pathway serves the files from, which every URI of the pathway's playlists and its
     * {@code BaseURL} start with: an absolute URI or a path, ending with {@code /}
     */
    public record Pathway(String id, String baseUri) {
        /**
         * Validates the pathway.
         *
         * @throws IllegalArgumentException if the identifier is empty or holds other characters, or the base URI does
         * not end with {@code /} or holds a double quote, a less-than sign, an ampersand or white space
         */
        public Pathway {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(baseUri, "baseUri");
            if (!PATHWAY_ID.matcher(id).matches()) {
                throw new IllegalArgumentException("pathway identifier \"" + id + "\" is not letters, digits, dots, "
                        + "underscores and hyphens");
            }
            checkUri("base URI of pathway " + id, baseUri);
            if (!baseUri.endsWith("/")) {
                throw new IllegalArgumentException("the base URI of pathway " + id + " does not end with /: "
                        + baseUri);
            }
        }
    }

    /**
     * Validates the content steering.
     *
     * @throws IllegalArgumentException if the server URI is empty or holds a double quote, a less-than sign, an
     * ampersand or white space, there is no pathway, or two pathways share an identifier
     */
    public ContentSteering {
        Objects.requireNonNull(serverUri, "serverUri");
        pathways = List.copyOf(pathways);
        if (serverUri.isEmpty()) {
            throw new IllegalArgumentException("an empty steering server URI");
        }
        checkUri("steering server URI", serverUri);
        if (pathways.isEmpty()) {
            throw new IllegalArgumentException("content steering without a pathway");
        }
        var ids = new HashSet<String>();
        for (var pathway : pathways) {
            if (!ids.add(pathway.id())) {
                throw new IllegalArgumentException("two pathways are identified as " + pathway.id());
            }
        }
    }

    /**
     * Returns content steering whose DASH players do not query the steering server before they start.
     *
     * @param serverUri the URI of the steering server
     * @param pathways the pathways, the default one first
     * @return the content steering
     * @throws IllegalArgumentException as the canonical constructor does
     */
    public static ContentSteering of(String serverUri, List<Pathway> pathways) {
        return new ContentSteering(serverUri, pathways, false);
    }

    /**
     * {@return the default pathway: the first}
     */
    public Pathway defaultPathway() {
        return pathways.getFirst();
    }

    /**
     * Rejects a URI that a quoted playlist attribute or a manifest element cannot hold as it is.
     *
     * @param what the URI, for the message
     * @param uri the URI
     * @throws IllegalArgumentException if it holds a double quote, a less-than sign, an ampersand or white space
     */
    private static void checkUri(String what, String uri) {
        if (uri.chars().anyMatch(character -> character == '"' || character == '<' || character == '&'
                || Character.isWhitespace(character))) {
            throw new IllegalArgumentException("the " + what + " holds a double quote, a less-than sign, an "
                    + "ampersand or white space: " + uri);
        }
    }
}
