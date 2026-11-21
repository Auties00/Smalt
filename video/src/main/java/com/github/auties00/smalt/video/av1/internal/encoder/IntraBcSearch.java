/* Ports libaom 3.13.1 (av1/common/mvref_common.h: av1_is_dv_valid; av1/encoder/intra_mode_search.c: the hash
   based search of rd_pick_intrabc_mode_sb and av1_intrabc_hash_search). Copyright (c) 2016, Alliance for Open
   Media; BSD 2-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.video.av1.internal.Av1Block;
import com.github.auties00.smalt.video.av1.internal.CoefficientSource;
import com.github.auties00.smalt.video.av1.internal.Cdf;
import com.github.auties00.smalt.video.av1.internal.EncoderBridge;
import com.github.auties00.smalt.video.av1.internal.FrameHeader;
import com.github.auties00.smalt.video.av1.internal.IpredDsp;
import com.github.auties00.smalt.video.av1.internal.ItxDsp;
import com.github.auties00.smalt.video.av1.internal.RefMvs;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.Tables;
import com.github.auties00.smalt.video.av1.internal.TaskContext;
import com.github.auties00.smalt.video.av1.internal.TileState;

import java.util.Arrays;

import static com.github.auties00.smalt.video.av1.internal.Tables.BLOCK_DIMENSIONS;

/**
 * Chooses and codes the intra block copy coding of the blocks of a still frame that allows it
 * ({@code allow_intrabc}): a block is predicted by a copy of an already reconstructed area of the
 * same tile, displaced by a whole number of samples, and its residual is coded with the transforms
 * of inter blocks.
 *
 * <p>The search tries the displacement vector candidates of the block's reference list and the
 * earlier positions whose 8x8 source samples equal the block's first 8x8 samples, keeps those the
 * specification allows, ranks them by the error of their copy of the reconstruction and the cost
 * of their vector, and codes the best one in full through the decoder's reconstruction,
 * with and without a residual. Each luma transform block chooses between the DCT and the identity
 * transform, which suits the sharp edges of screen content.
 *
 * <p>A displacement vector is allowed when its source lies in the tile, ends at least four 64x64
 * superblocks before the block in the tile's raster order and keeps to the wavefront of hardware
 * decoders ({@code av1_is_dv_valid}); this encoder also keeps the source inside the picture and
 * the vector within the range the vector syntax codes.
 *
 * <p>An instance belongs to one tile encoder and is used by one thread at a time.
 */
final class IntraBcSearch implements CoefficientSource {
    /**
     * The vector {@link #find} returns when the block has no allowed displacement vector.
     */
    static final int NONE = RefMvs.INVALID_MV;

    /**
     * The superblock delay between a block and the source of its copy ({@code INTRABC_DELAY_SB64}).
     */
    private static final int DELAY_SB64 = 4;

    /**
     * The largest displacement, in samples, on each axis: vectors are coded in 1/8 samples below
     * 2^14 in magnitude.
     */
    private static final int MAX_DISPLACEMENT = (1 << 11) - 1;

    /**
     * The largest magnitude of a coded vector difference, in 1/8 samples.
     */
    private static final int MAX_DIFFERENCE = 1 << 14;

    /**
     * The most hash table entries one block visits.
     */
    private static final int MAX_VISITS = 1024;

    /**
     * The most allowed hash matches one block ranks.
     */
    private static final int MAX_MATCHES = 32;

    /**
     * The frame.
     */
    private final StillFrameEncoder frame;

    /**
     * The tile's task context.
     */
    private final TaskContext t;

    /**
     * The tile's state.
     */
    private final TileState ts;

    /**
     * The block search whose costs and transform block coder this search shares.
     */
    private final StillBlockSearch search;

    /**
     * The coder that counts symbol costs.
     */
    private final RangeEncoder counter = new RangeEncoder();

    /**
     * The coefficient writer used to count coefficient costs.
     */
    private final CoefWriter coefWriter = new CoefWriter();

    /**
     * The saved samples of the block, per plane.
     */
    private final short[][] savedSamples = {new short[64 * 64], new short[64 * 64], new short[64 * 64]};

    /**
     * The saved above luma coefficient contexts.
     */
    private final byte[] savedALcoef = new byte[32];

    /**
     * The saved left luma coefficient contexts.
     */
    private final byte[] savedLLcoef = new byte[32];

    /**
     * The saved above chroma coefficient contexts.
     */
    private final byte[] savedACcoef = new byte[64];

    /**
     * The saved left chroma coefficient contexts.
     */
    private final byte[] savedLCcoef = new byte[64];

    /**
     * The saved above transform size contexts.
     */
    private final byte[] savedATx = new byte[32];

    /**
     * The saved left transform size contexts.
     */
    private final byte[] savedLTx = new byte[32];

    /**
     * The vector the displacement vector of the block being searched is coded against, a whole
     * number of samples on each axis.
     */
    private int predictor;

    /**
     * The displacement vector of the block being searched.
     */
    private int vector;

    /**
     * Whether the best coding of the block being searched codes no residual.
     */
    private boolean bestSkip;

    /**
     * The luma transform types the coefficient source chose or replays, in coding order.
     */
    private int[] types = new int[64];

    /**
     * The number of entries of {@link #types}.
     */
    private int nTypes;

    /**
     * Whether the coefficient source replays {@link #types} instead of choosing them.
     */
    private boolean replaying;

    /**
     * The coefficient cost of the reconstruction being run.
     */
    private long coefRate;

    /**
     * Creates the intra block copy search of a tile.
     *
     * @param frame the frame encoder
     * @param t the tile's task context
     * @param ts the tile's state
     * @param search the tile's block search
     */
    IntraBcSearch(StillFrameEncoder frame, TaskContext t, TileState ts, StillBlockSearch search) {
        this.frame = frame;
        this.t = t;
        this.ts = ts;
        this.search = search;
        counter.reset(false);
        counter.startCounting();
    }

    /**
     * Returns whether the block at the tile's current position may be coded with intra block copy
     * by this encoder: at least 8x8 samples and entirely inside the picture.
     *
     * @param bs the block size
     * @return {@code true} when the block is searched
     */
    boolean eligible(int bs) {
        var bw4 = BLOCK_DIMENSIONS[bs * 4];
        var bh4 = BLOCK_DIMENSIONS[bs * 4 + 1];
        return bw4 >= 2 && bh4 >= 2 && 4 * (t.bx + bw4) <= frame.width && 4 * (t.by + bh4) <= frame.height;
    }

    /**
     * Returns the vector a displacement vector is coded against, given the predictor the decoder
     * derives: the predictor floored to whole samples, which the decoder's whole-sample rounding of
     * the coded vector makes equivalent.
     *
     * @param pred the packed predictor
     * @return the packed whole-sample predictor
     */
    static int integerPredictor(int pred) {
        return RefMvs.mv((RefMvs.mvY(pred) >> 3) << 3, (RefMvs.mvX(pred) >> 3) << 3);
    }

    /**
     * Finds the best allowed displacement vector of the block at the tile's current position by
     * the error of its copy and the cost of the vector, and remembers it with
     * its predictor for {@link #trial} and {@link #apply}.
     *
     * @param bs the block size, {@link #eligible}
     * @param edgeFlags the block's intra edge flags
     * @return the packed vector, or {@link #NONE} when no candidate is allowed
     */
    int find(int bs, int edgeFlags) {
        var bw = BLOCK_DIMENSIONS[bs * 4] * 4;
        var bh = BLOCK_DIMENSIONS[bs * 4 + 1] * 4;
        predictor = integerPredictor(EncoderBridge.intrabcPredictor(t, bs, edgeFlags));
        var c = t.cand;
        var best = NONE;
        var bestCost = Long.MAX_VALUE;
        var x0 = 4 * t.bx;
        var y0 = 4 * t.by;
        for (var i = -1; i < c.count; i++) {
            var dv = i < 0 ? predictor : c.mv0[i];
            if (((RefMvs.mvY(dv) | RefMvs.mvX(dv)) & 7) != 0) {
                continue;
            }
            var cost = candidateCost(bs, dv, bestCost);
            if (cost < bestCost) {
                bestCost = cost;
                best = dv;
            }
        }
        var hash = frame.intrabcHash();
        var src = frame.source.data[0];
        var srcStride = frame.source.stride[0];
        var bucket = hash.bucketOf(src, srcStride, x0, y0);
        if (bucket < 0) {
            vector = best;
            return best;
        }
        var width = hash.width();
        var here = y0 * width + x0;
        var start = hash.start(bucket);
        var entry = upperBound(hash, start, hash.end(bucket), here);
        var visits = 0;
        var matches = 0;
        while (--entry >= start && visits++ < MAX_VISITS && matches < MAX_MATCHES) {
            var pos = hash.position(entry);
            var x = pos % width;
            var y = pos / width;
            if (y0 - y > MAX_DISPLACEMENT) {
                break;
            }
            if (x + bw > frame.width || !sameBlock(src, srcStride, x, y, x0, y0)) {
                continue;
            }
            var dv = RefMvs.mv((y - y0) * 8, (x - x0) * 8);
            if (!allowed(bs, dv)) {
                continue;
            }
            matches++;
            var cost = candidateCost(bs, dv, bestCost);
            if (cost < bestCost) {
                bestCost = cost;
                best = dv;
            }
        }
        vector = best;
        return best;
    }

    /**
     * Returns the first entry of a bucket's raster-ordered positions at or after a position.
     *
     * @param hash the index
     * @param from the first entry of the bucket
     * @param to the end of the bucket
     * @param position the raster position searched for
     * @return the entry
     */
    private static int upperBound(IntraBcHash hash, int from, int to, int position) {
        var lo = from;
        var hi = to;
        while (lo < hi) {
            var mid = (lo + hi) >>> 1;
            if (hash.position(mid) < position) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /**
     * Returns whether the 8x8 source samples at two positions are equal.
     *
     * @param src the source luma plane
     * @param stride the plane stride
     * @param x the first column of the candidate
     * @param y the first row of the candidate
     * @param x0 the first column of the block
     * @param y0 the first row of the block
     * @return {@code true} when the samples are equal
     */
    private static boolean sameBlock(short[] src, int stride, int x, int y, int x0, int y0) {
        for (var j = 0; j < IntraBcHash.SIZE; j++) {
            var a = (y + j) * stride + x;
            var b = (y0 + j) * stride + x0;
            for (var i = 0; i < IntraBcHash.SIZE; i++) {
                if (src[a + i] != src[b + i]) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Returns the model cost of a candidate vector: the squared error of the copy against the source,
     * chroma interpolated as the decoder predicts it, and the cost of the vector, or
     * {@link Long#MAX_VALUE} when the vector is not allowed or the cost reaches a bound.
     *
     * @param bs the block size
     * @param dv the packed vector
     * @param bound the cost at which the measure may stop
     * @return the cost
     */
    private long candidateCost(int bs, int dv, long bound) {
        if (!allowed(bs, dv)) {
            return Long.MAX_VALUE;
        }
        var rate = vectorRate(dv);
        var base = search.rd(rate, 0);
        if (base >= bound) {
            return Long.MAX_VALUE;
        }
        var bw = BLOCK_DIMENSIONS[bs * 4] * 4;
        var bh = BLOCK_DIMENSIONS[bs * 4 + 1] * 4;
        var src = frame.source.data[0];
        var srcStride = frame.source.stride[0];
        var cur = frame.f.cur;
        var plane = cur.data[0];
        var stride = cur.stride[0];
        var x0 = 4 * t.bx;
        var y0 = 4 * t.by;
        var x = x0 + (RefMvs.mvX(dv) >> 3);
        var y = y0 + (RefMvs.mvY(dv) >> 3);
        long sse = 0;
        for (var j = 0; j < bh; j++) {
            var s = (y0 + j) * srcStride + x0;
            var p = (y + j) * stride + x;
            for (var i = 0; i < bw; i++) {
                var d = src[s + i] - plane[p + i];
                sse += d * d;
            }
            if ((j & 7) == 7 && search.rd(rate, scale(sse)) >= bound) {
                return Long.MAX_VALUE;
            }
        }
        if (frame.layout != SequenceHeader.LAYOUT_I400) {
            var cw = bw >> frame.ssHor;
            var ch = bh >> frame.ssVer;
            var cx = x0 >> frame.ssHor;
            var cy = y0 >> frame.ssVer;
            var chromaStride = frame.source.stride[1];
            for (var pl = 1; pl < 3; pl++) {
                EncoderBridge.predictIntrabc(t, prediction, cw, bs, pl, dv);
                var chroma = frame.source.data[pl];
                for (var j = 0; j < ch; j++) {
                    var s = (cy + j) * chromaStride + cx;
                    for (var i = 0; i < cw; i++) {
                        var d = chroma[s + i] - prediction[j * cw + i];
                        sse += d * d;
                    }
                }
                if (search.rd(rate, scale(sse)) >= bound) {
                    return Long.MAX_VALUE;
                }
            }
        }
        return search.rd(rate, scale(sse));
    }

    /**
     * The chroma prediction of the candidate being measured.
     */
    private final short[] prediction = new short[64 * 64];

    /**
     * Returns the cost of the intra block copy flag and a displacement vector of the block being
     * searched.
     *
     * @param dv the packed vector
     * @return the cost in {@code 1 / 512} bits
     */
    private long vectorRate(int dv) {
        counter.startCounting();
        counter.encodeBool(ts.cdf, Cdf.INTRABC, 1);
        ModeWriter.writeMvResidual(counter, ts.cdf, dv, predictor, -1);
        return counter.cost();
    }

    /**
     * Returns whether a displacement vector of the block at the tile's current position is allowed
     * ({@code av1_is_dv_valid}), inside the picture and within the range of the vector syntax
     * against the block's predictor.
     *
     * @param bs the block size
     * @param dv the packed vector
     * @return {@code true} when the vector may be coded
     */
    private boolean allowed(int bs, int dv) {
        var dy = RefMvs.mvY(dv);
        var dx = RefMvs.mvX(dv);
        if (((dy | dx) & 7) != 0) {
            return false;
        }
        dy >>= 3;
        dx >>= 3;
        if (Math.abs(dy) > MAX_DISPLACEMENT || Math.abs(dx) > MAX_DISPLACEMENT
                || Math.abs(RefMvs.mvY(dv) - RefMvs.mvY(predictor)) > MAX_DIFFERENCE
                || Math.abs(RefMvs.mvX(dv) - RefMvs.mvX(predictor)) > MAX_DIFFERENCE) {
            return false;
        }
        var bw = BLOCK_DIMENSIONS[bs * 4] * 4;
        var bh = BLOCK_DIMENSIONS[bs * 4 + 1] * 4;
        var srcTop = 4 * t.by + dy;
        var srcLeft = 4 * t.bx + dx;
        var srcBottom = srcTop + bh;
        var srcRight = srcLeft + bw;
        var tileTop = 4 * ts.rowStart;
        var tileLeft = 4 * ts.colStart;
        if (srcTop < tileTop || srcLeft < tileLeft || srcBottom > 4 * ts.rowEnd || srcRight > 4 * ts.colEnd
                || srcBottom > frame.height || srcRight > frame.width) {
            return false;
        }
        if (frame.layout != SequenceHeader.LAYOUT_I400) {
            if (bw < 8 && frame.ssHor != 0 && srcLeft < tileLeft + 4) {
                return false;
            }
            if (bh < 8 && frame.ssVer != 0 && srcTop < tileTop + 4) {
                return false;
            }
        }
        var activeSbRow = (4 * t.by) >> 6;
        var activeSb64Col = (4 * t.bx) >> 6;
        var srcSbRow = (srcBottom - 1) >> 6;
        var srcSb64Col = (srcRight - 1) >> 6;
        var sb64PerRow = ((ts.colEnd - ts.colStart - 1) >> 4) + 1;
        var activeSb64 = activeSbRow * sb64PerRow + activeSb64Col;
        var srcSb64 = srcSbRow * sb64PerRow + srcSb64Col;
        if (srcSb64 >= activeSb64 - DELAY_SB64) {
            return false;
        }
        var gradient = 1 + DELAY_SB64;
        var wavefrontOffset = gradient * (activeSbRow - srcSbRow);
        return srcSbRow <= activeSbRow && srcSb64Col < activeSb64Col - DELAY_SB64 + wavefrontOffset;
    }

    /**
     * Converts a squared error at the frame's bit depth to the 8-bit scale.
     *
     * @param sse the squared error
     * @return the scaled error
     */
    private long scale(long sse) {
        var shift = frame.distShift;
        return shift == 0 ? sse : (sse + (1L << (shift - 1))) >> shift;
    }

    /**
     * Saves the samples and the coefficient and transform size contexts of the block at the
     * tile's current position, which {@link #trial} and {@link #apply} change.
     *
     * @param bs the block size
     */
    void save(int bs) {
        copyState(bs, true);
    }

    /**
     * Restores what {@link #save} saved.
     *
     * @param bs the block size
     */
    void restore(int bs) {
        copyState(bs, false);
    }

    /**
     * Copies the samples and contexts of the block between the frame and the saved state.
     *
     * @param bs the block size
     * @param save whether the frame is copied into the saved state
     */
    private void copyState(int bs, boolean save) {
        var cur = frame.f.cur;
        var planes = frame.layout == SequenceHeader.LAYOUT_I400 ? 1 : 3;
        var bw = BLOCK_DIMENSIONS[bs * 4] * 4;
        var bh = BLOCK_DIMENSIONS[bs * 4 + 1] * 4;
        for (var p = 0; p < planes; p++) {
            var ssx = p == 0 ? 0 : frame.ssHor;
            var ssy = p == 0 ? 0 : frame.ssVer;
            var stride = cur.stride[p == 0 ? 0 : 1];
            var x0 = (4 * t.bx) >> ssx;
            var y0 = (4 * t.by) >> ssy;
            var w = bw >> ssx;
            var h = bh >> ssy;
            var data = cur.data[p];
            var buf = savedSamples[p];
            for (var y = 0; y < h; y++) {
                if (save) {
                    System.arraycopy(data, (y0 + y) * stride + x0, buf, y * w, w);
                } else {
                    System.arraycopy(buf, y * w, data, (y0 + y) * stride + x0, w);
                }
            }
        }
        var base = t.bx & 16;
        var cbase = base >> frame.ssHor;
        if (save) {
            System.arraycopy(t.a.lcoef, base, savedALcoef, base, 16);
            System.arraycopy(t.l.lcoef, 0, savedLLcoef, 0, 32);
            System.arraycopy(t.a.ccoef, 0, savedACcoef, 0, 64);
            System.arraycopy(t.l.ccoef, 0, savedLCcoef, 0, 64);
            System.arraycopy(t.a.tx, base, savedATx, base, 16);
            System.arraycopy(t.l.tx, 0, savedLTx, 0, 32);
        } else {
            System.arraycopy(savedALcoef, base, t.a.lcoef, base, 16);
            System.arraycopy(savedLLcoef, 0, t.l.lcoef, 0, 32);
            System.arraycopy(savedACcoef, cbase, t.a.ccoef, cbase, 16 >> frame.ssHor);
            System.arraycopy(savedACcoef, 32 + cbase, t.a.ccoef, 32 + cbase, 16 >> frame.ssHor);
            System.arraycopy(savedLCcoef, 0, t.l.ccoef, 0, 64);
            System.arraycopy(savedATx, base, t.a.tx, base, 16);
            System.arraycopy(savedLTx, 0, t.l.tx, 0, 32);
        }
    }

    /**
     * Codes the block at the tile's current position with the vector {@link #find} chose, with and
     * without a residual, from the state {@link #save} saved, keeps the cheaper coding for
     * {@link #apply} and returns its cost; the samples and contexts are left changed, and the
     * caller restores them.
     *
     * @param bs the block size
     * @return the cost, including every symbol of the block but its partition
     */
    long trial(int bs) {
        var bx4 = t.bx & 31;
        var by4 = t.by & 31;
        var skipCtx = Cdf.SKIP + (t.a.skip[bx4] + t.l.skip[by4]) * 2;
        var dvRate = vectorRate(vector);
        replaying = false;
        reconstruct(bs, true);
        var skipDist = distortion(bs);
        var skipCost = search.rd(dvRate + search.boolCost(skipCtx, 1), skipDist);
        restore(bs);
        var codedRate = dvRate + search.boolCost(skipCtx, 0) + reconstruct(bs, false);
        var codedDist = distortion(bs);
        var codedCost = search.rd(codedRate, codedDist);
        bestSkip = skipCost <= codedCost;
        lastDistortion = bestSkip ? skipDist : codedDist;
        lastCost = Math.min(skipCost, codedCost);
        return lastCost;
    }

    /**
     * The cost of the coding {@link #trial} kept.
     */
    private long lastCost;

    /**
     * Returns the cost of the coding {@link #trial} kept.
     *
     * @return the cost
     */
    long trialCost() {
        return lastCost;
    }

    /**
     * The luma and chroma squared error of the coding {@link #trial} kept, at the 8-bit scale.
     */
    private long lastDistortion;

    /**
     * Returns the squared error of the coding {@link #trial} kept, at the 8-bit scale.
     *
     * @return the squared error
     */
    long lastDistortion() {
        return lastDistortion;
    }

    /**
     * Codes the block at the tile's current position as {@link #trial} chose, from the state
     * {@link #save} saved, leaves it reconstructed with its contexts updated as the decoder updates
     * them, records it in the motion vector records and in a decision.
     *
     * @param bs the block size
     * @param d receives the decision
     */
    void apply(int bs, StillBlock d) {
        d.nTypes = 0;
        replaying = !bestSkip;
        reconstruct(bs, bestSkip);
        replaying = false;
        d.intrabc = true;
        d.dv = vector;
        d.skip = bestSkip;
        d.yMode = IpredDsp.DC_PRED;
        d.yAngle = 0;
        d.uvMode = IpredDsp.DC_PRED;
        d.uvAngle = 0;
        d.cflAlpha[0] = 0;
        d.cflAlpha[1] = 0;
        d.palSz[0] = 0;
        d.palSz[1] = 0;
        d.tx = Tables.MAX_TXFM_SIZE_FOR_BS[bs * 4];
        if (!bestSkip) {
            for (var i = 0; i < nTypes; i++) {
                d.addType(types[i]);
            }
        }
        updateContexts(bs, bestSkip, frame.layout != SequenceHeader.LAYOUT_I400);
        EncoderBridge.splatIntrabc(t, bs, vector);
    }

    /**
     * Runs the decoder's reconstruction of the block at the tile's current position with the
     * remembered vector, with this search as the coefficient source, and returns the cost of the
     * transform split flags and the coefficients.
     *
     * @param bs the block size
     * @param skip whether the block codes no residual
     * @return the cost in {@code 1 / 512} bits
     */
    private long reconstruct(int bs, boolean skip) {
        var b = t.b;
        prepare(b, bs, skip, vector);
        counter.startCounting();
        writeTransformSplit(counter, bs, b);
        var rate = counter.cost();
        coefRate = 0;
        if (!replaying) {
            nTypes = 0;
        }
        typeCursor = 0;
        t.coefSource = this;
        try {
            EncoderBridge.reconIntrabc(t, bs, b);
        } finally {
            t.coefSource = null;
        }
        return rate + coefRate;
    }

    /**
     * The next replayed luma transform type.
     */
    private int typeCursor;

    /**
     * Sets the fields of the block the decoder's reconstruction of an intra block copy block reads.
     *
     * @param b the block
     * @param bs the block size
     * @param skip whether the block codes no residual
     * @param dv the packed displacement vector
     */
    static void prepare(Av1Block b, int bs, boolean skip, int dv) {
        b.bs = bs;
        b.intra = false;
        b.skip = skip;
        b.skipMode = false;
        b.segId = 0;
        b.mv[0] = dv;
        b.yMode = IpredDsp.DC_PRED;
        b.uvMode = IpredDsp.DC_PRED;
        b.palSz[0] = 0;
        b.palSz[1] = 0;
        b.txSplit0 = 0;
        b.txSplit1 = 0;
    }

    /**
     * Writes the transform partition of an intra block copy block, unsplit, and sets its transform
     * sizes and transform size contexts as the decoder's {@code read_vartx_tree} does.
     *
     * @param ec the coder, counting or recording
     * @param bs the block size
     * @param b the block, with its skip flag set
     */
    void writeTransformSplit(RangeEncoder ec, int bs, Av1Block b) {
        var hdr = frame.hdr;
        var bx4 = t.bx & 31;
        var by4 = t.by & 31;
        var bw4 = BLOCK_DIMENSIONS[bs * 4];
        var bh4 = BLOCK_DIMENSIONS[bs * 4 + 1];
        var bwl = BLOCK_DIMENSIONS[bs * 4 + 2];
        var bhl = BLOCK_DIMENSIONS[bs * 4 + 3];
        var switchable = hdr.txfmMode == FrameHeader.TX_SWITCHABLE;
        b.maxYtx = Tables.MAX_TXFM_SIZE_FOR_BS[bs * 4];
        if (!b.skip && (hdr.segLossless[0] || b.maxYtx == 0)) {
            b.maxYtx = 0;
            b.uvtx = 0;
            if (switchable) {
                Arrays.fill(t.a.tx, bx4, bx4 + (1 << bwl), (byte) 0);
                Arrays.fill(t.l.tx, by4, by4 + (1 << bhl), (byte) 0);
            }
            return;
        }
        b.uvtx = Tables.MAX_TXFM_SIZE_FOR_BS[bs * 4 + frame.layout];
        if (!switchable || b.skip) {
            if (switchable) {
                Arrays.fill(t.a.tx, bx4, bx4 + (1 << bwl), (byte) bwl);
                Arrays.fill(t.l.tx, by4, by4 + (1 << bhl), (byte) bhl);
            }
            return;
        }
        var ytx = b.maxYtx;
        var tw = Tables.TX_W[ytx];
        var th = Tables.TX_H[ytx];
        var txw = Tables.TX_LW[ytx];
        var txh = Tables.TX_LH[ytx];
        var cat = 2 * (4 - Tables.TX_MAX[ytx]);
        for (var y = 0; y < bh4; y += th) {
            for (var x = 0; x < bw4; x += tw) {
                var a = t.a.tx[bx4 + x] < txw ? 1 : 0;
                var l = t.l.tx[by4 + y] < txh ? 1 : 0;
                ec.encodeBool(ts.cdf, Cdf.TXPART + (cat * 3 + a + l) * 2, 0);
                Arrays.fill(t.a.tx, bx4 + x, bx4 + x + tw, (byte) txw);
                Arrays.fill(t.l.tx, by4 + y, by4 + y + th, (byte) txh);
            }
        }
    }

    /**
     * Updates the mode, palette, skip and intra contexts of an intra block copy block as the
     * decoder does after reconstructing it; the transform size contexts are
     * {@link #writeTransformSplit}'s.
     *
     * @param bs the block size
     * @param skip whether the block codes no residual
     * @param chroma whether the block codes chroma
     */
    void updateContexts(int bs, boolean skip, boolean chroma) {
        var bx4 = t.bx & 31;
        var by4 = t.by & 31;
        var bw4 = BLOCK_DIMENSIONS[bs * 4];
        var bh4 = BLOCK_DIMENSIONS[bs * 4 + 1];
        var bwl = (byte) BLOCK_DIMENSIONS[bs * 4 + 2];
        var bhl = (byte) BLOCK_DIMENSIONS[bs * 4 + 3];
        var skipFlag = (byte) (skip ? 1 : 0);
        Arrays.fill(t.a.txIntra, bx4, bx4 + bw4, bwl);
        Arrays.fill(t.l.txIntra, by4, by4 + bh4, bhl);
        Arrays.fill(t.a.mode, bx4, bx4 + bw4, (byte) IpredDsp.DC_PRED);
        Arrays.fill(t.l.mode, by4, by4 + bh4, (byte) IpredDsp.DC_PRED);
        Arrays.fill(t.a.palSz, bx4, bx4 + bw4, (byte) 0);
        Arrays.fill(t.l.palSz, by4, by4 + bh4, (byte) 0);
        Arrays.fill(t.palSzUv, bx4, bx4 + bw4, (byte) 0);
        Arrays.fill(t.palSzUv, 32 + by4, 32 + by4 + bh4, (byte) 0);
        Arrays.fill(t.a.segPred, bx4, bx4 + bw4, (byte) 0);
        Arrays.fill(t.l.segPred, by4, by4 + bh4, (byte) 0);
        Arrays.fill(t.a.skipMode, bx4, bx4 + bw4, (byte) 0);
        Arrays.fill(t.l.skipMode, by4, by4 + bh4, (byte) 0);
        Arrays.fill(t.a.intra, bx4, bx4 + bw4, (byte) 0);
        Arrays.fill(t.l.intra, by4, by4 + bh4, (byte) 0);
        Arrays.fill(t.a.skip, bx4, bx4 + bw4, skipFlag);
        Arrays.fill(t.l.skip, by4, by4 + bh4, skipFlag);
        if (chroma) {
            var cbx4 = bx4 >> frame.ssHor;
            var cby4 = by4 >> frame.ssVer;
            var cbw4 = (bw4 + frame.ssHor) >> frame.ssHor;
            var cbh4 = (bh4 + frame.ssVer) >> frame.ssVer;
            Arrays.fill(t.a.uvmode, cbx4, cbx4 + cbw4, (byte) IpredDsp.DC_PRED);
            Arrays.fill(t.l.uvmode, cby4, cby4 + cbh4, (byte) IpredDsp.DC_PRED);
        }
    }

    /**
     * Returns the luma and chroma squared error of the block at the tile's current position against
     * the source, at the 8-bit scale.
     *
     * @param bs the block size
     * @return the squared error
     */
    private long distortion(int bs) {
        var cur = frame.f.cur;
        var planes = frame.layout == SequenceHeader.LAYOUT_I400 ? 1 : 3;
        var bw = BLOCK_DIMENSIONS[bs * 4] * 4;
        var bh = BLOCK_DIMENSIONS[bs * 4 + 1] * 4;
        long sse = 0;
        for (var p = 0; p < planes; p++) {
            var ssx = p == 0 ? 0 : frame.ssHor;
            var ssy = p == 0 ? 0 : frame.ssVer;
            var stride = cur.stride[p == 0 ? 0 : 1];
            var srcStride = frame.source.stride[p == 0 ? 0 : 1];
            var x0 = (4 * t.bx) >> ssx;
            var y0 = (4 * t.by) >> ssy;
            var w = bw >> ssx;
            var h = bh >> ssy;
            var data = cur.data[p];
            var src = frame.source.data[p];
            for (var y = 0; y < h; y++) {
                var d = (y0 + y) * stride + x0;
                var s = (y0 + y) * srcStride + x0;
                for (var x = 0; x < w; x++) {
                    var e = src[s + x] - data[d + x];
                    sse += e * e;
                }
            }
        }
        return scale(sse);
    }

    @Override
    public int code(TaskContext tc, byte[] a, int aOff, byte[] l, int lOff, int tx, int bs, Av1Block b,
                    boolean intra, int plane, int[] cf) {
        var hdr = frame.hdr;
        var lossless = frame.quant.lossless();
        var ssHor = frame.ssHor;
        var ssVer = frame.ssVer;
        var x = plane == 0 ? 4 * tc.bx : 4 * (tc.bx >> ssHor);
        var y = plane == 0 ? 4 * tc.by : 4 * (tc.by >> ssVer);
        var cur = frame.f.cur;
        var dst = cur.data[plane];
        var dstStride = cur.stride[plane != 0 ? 1 : 0];
        var src = frame.source.data[plane];
        var srcStride = frame.source.stride[plane != 0 ? 1 : 0];
        var dstOff = y * dstStride + x;
        var srcOff = y * srcStride + x;
        var txb = search.txb;
        int txtp;
        if (plane != 0) {
            txtp = lossless || Tables.TX_MAX[tx] >= 4 ? 0 : EncoderBridge.uvInterTxtp(tx, tc.txtp);
        } else if (replaying) {
            txtp = types[typeCursor++];
        } else {
            txtp = lossless || Tables.TX_MAX[tx] >= 4 ? 0
                    : chooseLumaType(a, aOff, l, lOff, tx, bs, src, srcOff, srcStride, dst, dstOff, dstStride);
            if (nTypes == types.length) {
                types = Arrays.copyOf(types, nTypes * 2);
            }
            types[nTypes++] = txtp;
        }
        txb.quantize(plane, tx, txtp, src, srcOff, srcStride, dst, dstOff, dstStride);
        var codedType = lossless ? ItxDsp.WHT_WHT : txtp;
        counter.startCounting();
        var ctx = coefWriter.write(counter, ts.cdf, a, aOff, l, lOff, tx, bs, plane, false, 0, hdr.reducedTxtpSet,
                hdr.segQidx[0], codedType, txb.levels, 0, txb.eob, ssHor, ssVer);
        coefRate += counter.cost();
        tc.cfCtx = ctx;
        if (txb.eob == 0) {
            tc.txtp = lossless ? ItxDsp.WHT_WHT : 0;
            return -1;
        }
        tc.txtp = codedType;
        txb.dequantizeInto(plane, tx, cf);
        return txb.eob - 1;
    }

    /**
     * Chooses the transform type of a luma transform block between the DCT and the identity
     * transform by the cost of its coefficients and the squared error of its reconstruction.
     *
     * @param a the above coefficient contexts
     * @param aOff the first above entry
     * @param l the left coefficient contexts
     * @param lOff the first left entry
     * @param tx the transform size
     * @param bs the block size
     * @param src the source plane
     * @param srcOff the offset of the transform block in the source
     * @param srcStride the source stride
     * @param dst the plane holding the prediction
     * @param dstOff the offset of the transform block in the plane
     * @param dstStride the plane stride
     * @return the type
     */
    private int chooseLumaType(byte[] a, int aOff, byte[] l, int lOff, int tx, int bs, short[] src, int srcOff,
                               int srcStride, short[] dst, int dstOff, int dstStride) {
        var hdr = frame.hdr;
        var txb = search.txb;
        var w = Tables.TX_W[tx] * 4;
        var h = Tables.TX_H[tx] * 4;
        var best = 0;
        var bestCost = Long.MAX_VALUE;
        for (var type : LUMA_TYPES) {
            var sse = txb.code(0, tx, type, src, srcOff, srcStride, dst, dstOff, dstStride, w, h, false);
            counter.startCounting();
            coefWriter.write(counter, ts.cdf, a, aOff, l, lOff, tx, bs, 0, false, 0, hdr.reducedTxtpSet,
                    hdr.segQidx[0], type, txb.levels, 0, txb.eob, frame.ssHor, frame.ssVer);
            var cost = search.rd(counter.cost(), scale(sse));
            if (cost < bestCost) {
                bestCost = cost;
                best = type;
            }
        }
        return best;
    }

    /**
     * The luma transform types searched: the DCT and the identity transform, which every inter
     * transform set below 64 samples holds.
     */
    private static final int[] LUMA_TYPES = {0, 9};
}
