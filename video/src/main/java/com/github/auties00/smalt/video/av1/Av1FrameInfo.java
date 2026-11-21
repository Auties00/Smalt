package com.github.auties00.smalt.video.av1;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds what an AV1 stream signals about one output frame beyond its picture: the layer it was
 * decoded from, its intended display size, the ITU-T T.35 and timecode metadata OBUs of its
 * temporal unit, and its film grain parameters. {@link Av1Decoder#frameInfo()} returns it.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param temporalId the {@code temporal_id} of the OBUs that showed the frame, from 0 to 7; 0 for
 * a stream without OBU extension headers
 * @param spatialId the {@code spatial_id} of the OBUs that showed the frame, from 0 to 3; 0 for a
 * stream without OBU extension headers
 * @param renderWidth the intended display width ({@code RenderWidth}, AV1 specification 6.8.6),
 * which the frame header may set apart from the frame width; the frame width when it does not
 * @param renderHeight the intended display height ({@code RenderHeight}); the frame height when the
 * frame header does not set it apart
 * @param itutT35 the ITU-T T.35 metadata OBUs of the temporal unit that showed the frame, in stream
 * order, unmodifiable
 * @param timecode the last timecode metadata OBU of the temporal unit that showed the frame, if any
 * @param filmGrain the film grain parameters of the frame ({@code film_grain_params()} with
 * {@code apply_grain} set, its {@code grain_seed} as the seed), whether or not the decoder
 * synthesized the grain; empty when the frame applies none
 */
public record Av1FrameInfo(int temporalId, int spatialId, int renderWidth, int renderHeight,
                           List<Av1ItutT35> itutT35, Optional<Av1Timecode> timecode,
                           Optional<Av1FilmGrain> filmGrain) {
    /**
     * Validates the information and copies the list.
     *
     * @throws IllegalArgumentException if an identifier is outside its range or a render dimension
     * is outside 1 to 65536
     */
    public Av1FrameInfo {
        if (temporalId < 0 || temporalId > 7) {
            throw new IllegalArgumentException("temporal id outside 0 to 7: " + temporalId);
        }
        if (spatialId < 0 || spatialId > 3) {
            throw new IllegalArgumentException("spatial id outside 0 to 3: " + spatialId);
        }
        if (renderWidth < 1 || renderWidth > 65536 || renderHeight < 1 || renderHeight > 65536) {
            throw new IllegalArgumentException("render size outside 1 to 65536: " + renderWidth + "x"
                    + renderHeight);
        }
        itutT35 = List.copyOf(itutT35);
        Objects.requireNonNull(timecode, "timecode");
        Objects.requireNonNull(filmGrain, "filmGrain");
    }
}
