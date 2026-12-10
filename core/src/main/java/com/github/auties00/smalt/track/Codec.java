package com.github.auties00.smalt.track;

import com.github.auties00.smalt.MediaFormat;

import java.util.OptionalInt;

/**
 * Enumerates the coding formats an elementary stream can use.
 *
 * <p>Demuxers identify every track they recognize, including tracks whose codec this module
 * cannot decode, so callers can report precisely what an input contains. Each constant names the
 * {@link TrackKind} of stream it codes and a short lowercase name used in diagnostics.
 *
 * <p>Constants may be added in minor releases as new formats are recognized, so a {@code switch}
 * over this type needs a {@code default} branch.
 *
 * <p>Instances are immutable and thread-safe.
 */
public enum Codec implements MediaFormat {
    /**
     * ITU-T H.264 / MPEG-4 AVC.
     */
    H264(TrackKind.VIDEO, "h264"),

    /**
     * ITU-T H.265 / MPEG-H HEVC.
     */
    HEVC(TrackKind.VIDEO, "hevc"),

    /**
     * ITU-T H.266 / MPEG-I VVC.
     */
    VVC(TrackKind.VIDEO, "vvc"),

    /**
     * VP8.
     */
    VP8(TrackKind.VIDEO, "vp8"),

    /**
     * VP9.
     */
    VP9(TrackKind.VIDEO, "vp9"),

    /**
     * AOMedia AV1.
     */
    AV1(TrackKind.VIDEO, "av1"),

    /**
     * MPEG-4 Part 2 Visual (DivX, Xvid).
     */
    MPEG4_PART2(TrackKind.VIDEO, "mpeg4"),

    /**
     * ITU-T H.263.
     */
    H263(TrackKind.VIDEO, "h263"),

    /**
     * Sorenson Spark, the Sorenson H.263 of Flash Video (FLV codec identifier 2, the video of SWF 6 and later).
     *
     * <p>A packet is one picture: a Sorenson picture header (a 17-bit start code, a version of 0 or 1, the picture
     * size and type) followed by H.263 macroblocks without groups of blocks. Version 1 codes coefficient escapes
     * with 7 or 11-bit levels. A disposable inter picture (picture type 2) is a P-picture no later picture
     * predicts from. The codec carries no configuration.
     */
    FLV1(TrackKind.VIDEO, "flv1"),

    /**
     * Intel H.263 ({@code I263}), the H.263 variant of Intel's Video for Windows and ActiveMovie codec, after an early
     * draft of H.263 version 2: H.263 macroblocks behind a picture header of Intel's own, with custom picture sizes,
     * the deblocking filter and the improved PB-frames of that draft.
     *
     * <p>A packet is one picture, a PB-frame both of its pictures; a packet of at most 8 bytes codes no picture (a
     * dropped frame, or the display of the P-part of the PB-frame before). The configuration is the stream's
     * {@code BITMAPINFOHEADER}, as AVI and Matroska ({@code V_MS/VFW/FOURCC}) store it. Its tracks demux and remux
     * between AVI and Matroska.
     */
    INTEL_H263(TrackKind.VIDEO, "h263i"),

    // TODO: Microsoft MPEG-4 v1, v2 and v3 and Windows Media Video 7 and 8 decoding: Microsoft published no
    // specification of these bitstreams, whose variable length code tables are their own, and the only decoder whose
    // source is available is FFmpeg's (LGPL), so no decoder can be written from a permitted source.
    /**
     * Microsoft MPEG-4 version 1, the pre-standard MPEG-4 Part 2 derivative of the Video for Windows FourCCs
     * {@code MPG4} and {@code MP41}.
     *
     * <p>A packet is one picture. The configuration is the stream's {@code BITMAPINFOHEADER}, as AVI and Matroska
     * ({@code V_MS/VFW/FOURCC}) store it. Its tracks demux (AVI, ASF, Matroska) and remux between AVI and Matroska,
     * but no Smalt artifact decodes it: Microsoft has published no specification of the bitstream.
     */
    MSMPEG4V1(TrackKind.VIDEO, "msmpeg4v1"),

    /**
     * Microsoft MPEG-4 version 2, the FourCCs {@code MP42} and {@code DIV2}, with packets and configuration as for
     * {@link #MSMPEG4V1}. No Smalt artifact decodes it.
     */
    MSMPEG4V2(TrackKind.VIDEO, "msmpeg4v2"),

    /**
     * Microsoft MPEG-4 version 3, the codec of the FourCC {@code MP43} that DivX ;-) 3 ({@code DIV3} to
     * {@code DIV6}) and its clones ({@code AP41}, {@code COL0}, {@code COL1}, {@code MPG3}) copied, with packets and
     * configuration as for {@link #MSMPEG4V1}. No Smalt artifact decodes it.
     */
    MSMPEG4V3(TrackKind.VIDEO, "msmpeg4v3"),

    /**
     * Windows Media Video 7, the FourCC {@code WMV1}, derived from {@link #MSMPEG4V3}, with packets and configuration
     * as for {@link #MSMPEG4V1}. No Smalt artifact decodes it.
     */
    WMV1(TrackKind.VIDEO, "wmv1"),

    /**
     * Windows Media Video 8, the FourCC {@code WMV2}, with packets and configuration as for {@link #MSMPEG4V1}: the
     * {@code BITMAPINFOHEADER} is followed by the 4 bytes of the codec's own extra data. No Smalt artifact decodes it.
     */
    WMV2(TrackKind.VIDEO, "wmv2"),

    /**
     * ISO/IEC 11172-2 MPEG-1 video, {@code stream_type 0x01} of MPEG transport streams and the Matroska
     * {@code V_MPEG1} codec.
     *
     * <p>A packet is one picture as the elementary stream codes it, from its start codes on. The closed captions it
     * carries in ATSC user data are read by {@link com.github.auties00.smalt.subtitle.ClosedCaptions}.
     */
    MPEG1_VIDEO(TrackKind.VIDEO, "mpeg1video"),

    /**
     * ITU-T H.262 / ISO/IEC 13818-2 MPEG-2 video, {@code stream_type 0x02} of MPEG transport streams and the
     * Matroska {@code V_MPEG2} codec.
     *
     * <p>A packet is one picture as the elementary stream codes it, from its start codes on (the transport stream
     * demuxer passes one PES packet per packet). The closed captions it carries in ATSC user data are read by
     * {@link com.github.auties00.smalt.subtitle.ClosedCaptions}.
     */
    MPEG2_VIDEO(TrackKind.VIDEO, "mpeg2video"),

    /**
     * SMPTE ST 421 VC-1 video in all three profiles: the simple and main profiles (Windows Media Video 9, FourCC
     * {@code WMV3}) and the advanced profile ({@code WVC1}, {@code WMVA}, {@code stream_type 0xEA} of MPEG
     * transport streams, the {@code vc-1} sample entry of MP4).
     *
     * <p>A simple or main profile packet is one frame (a packet of at most one byte is a skipped frame), decoded with
     * the 4-byte STRUCT_C of SMPTE ST 421 Annex J in {@link Track#codecConfig()} and the track's picture size. An
     * advanced profile packet holds the bitstream data units of one or more pictures with their start codes; the
     * configuration, when present, holds the sequence header and entry point the same way.
     */
    VC1(TrackKind.VIDEO, "vc1"),

    // TODO: Windows Media Video 9 Image decoding: the sprite coding (the picture's sprite transforms and the blending
    // of two sprites) is not part of SMPTE ST 421 and Microsoft published no other specification of it, so no decoder
    // can be written from a permitted source.
    /**
     * Windows Media Video 9 Image ({@code WMVP}), the slideshow codec that codes sprites with the {@link #VC1} main
     * profile and moves them by per-picture transforms.
     *
     * <p>A packet is one picture. The configuration is the stream's {@code BITMAPINFOHEADER}, as AVI and Matroska
     * ({@code V_MS/VFW/FOURCC}) store it. Its tracks demux (ASF, AVI, Matroska) and remux between AVI and Matroska,
     * but no Smalt artifact decodes it: Microsoft has published no specification of the sprite coding.
     */
    WMV3_IMAGE(TrackKind.VIDEO, "wmv3image"),

    /**
     * Windows Media Video 9 Image version 2 ({@code WVP2}), the variant of {@link #WMV3_IMAGE} built on the
     * {@link #VC1} advanced profile, with packets and configuration as for {@link #WMV3_IMAGE}. No Smalt artifact
     * decodes it.
     */
    VC1_IMAGE(TrackKind.VIDEO, "vc1image"),

    /**
     * Motion JPEG: every frame is an independent JPEG.
     */
    MJPEG(TrackKind.VIDEO, "mjpeg"),

    /**
     * Motion JPEG 2000 (ISO/IEC 15444-3): every frame is an independent JPEG 2000 image.
     *
     * <p>A packet is one frame in one of three forms: a JP2 file (a frame that starts with the JPEG 2000 signature
     * box), a raw codestream (one that starts with the {@code SOC} and {@code SIZ} markers {@code FF 4F FF 51}), or
     * the sequence of boxes a Motion JPEG 2000 sample holds, one Contiguous Codestream box ({@code jp2c}) for a
     * progressive frame and two, the earlier field first, for an interlaced one, possibly with a JP2 Header box
     * ({@code jp2h}) that describes them. The configuration, when the track has one, is the JP2 Header box (header
     * included) of the {@code mjp2} sample entry: it declares the color space and the channels of the frames whose
     * packet carries no JP2 header of its own.
     */
    JPEG2000(TrackKind.VIDEO, "jpeg2000"),

    /**
     * JPEG XS (ISO/IEC 21122): every frame is a JPEG XS codestream, intra coded unless it uses temporal differential
     * coding.
     *
     * <p>A packet is one frame: a codestream (starting with the {@code SOC} and {@code CAP} markers
     * {@code FF 10 FF 50}) or, for an interlaced frame, its two field codestreams one after the other, the earlier
     * field first. The configuration, when the track has one, is the content of the {@code jpvi} and {@code jxpl}
     * boxes of the {@code jxsm} sample entry ({@code VideoTrack} carries the rest of the description).
     */
    JPEG_XS(TrackKind.VIDEO, "jpegxs"),

    /**
     * Apple ProRes.
     */
    PRORES(TrackKind.VIDEO, "prores"),

    /**
     * Avid DNxHD and DNxHR, the VC-3 format of SMPTE ST 2019-1.
     *
     * <p>A packet is one frame: its coding units (two for field-encoded interlaced frames),
     * possibly followed by the alpha Avid's QuickTime encoders store after the video and the size
     * of the video part in four big-endian bytes. The configuration is the QuickTime sample entry
     * type in ASCII ({@code AVdn} or {@code AVdh}), optionally followed by the extension atoms of
     * Avid's sample descriptions ({@code ACLR}, {@code APRG}, {@code ARES}, {@code AALP} and
     * {@code ADHR}, sizes and types included), which QuickTime and Matroska muxers write into the
     * sample description; an {@code AALP} atom declares the alpha stored after the video.
     */
    DNXHD(TrackKind.VIDEO, "dnxhd"),

    /**
     * DV video: the 25 Mb/s DV of IEC 61834-2 (MiniDV, DVCAM), the DV-based 25 and 50 Mb/s formats of SMPTE ST 314
     * (DVCPRO, DVCPRO50) and the 100 Mb/s DVCPRO HD of SMPTE ST 370.
     *
     * <p>A packet is one frame as its DIF (digital interface) blocks carry it: DIF sequences of 150 blocks of 80
     * bytes, holding the video and also the frame's audio, subcode and auxiliary data, 120000 bytes for 525/60 DV
     * and 144000 for 625/50 DV, twice and four times that at 50 and 100 Mb/s. A 720-line DVCPRO HD packet is one
     * video frame, two DIF channels. Every frame is a key frame and the codec carries no configuration.
     */
    DV(TrackKind.VIDEO, "dv"),

    /**
     * Xiph.Org Theora.
     *
     * <p>A packet is one frame; an empty packet repeats the previous frame, and a frame whose frame type bit (bit 6
     * of its first byte) is clear is a key frame. The configuration is the three Theora headers (identification,
     * comment and setup), Xiph-laced as for {@link #VORBIS}.
     */
    THEORA(TrackKind.VIDEO, "theora"),

    /**
     * FFV1, the lossless intra-frame video codec of RFC 9043.
     *
     * <p>A packet is one frame. Versions 0 and 1 carry no configuration; version 3 and later carry the
     * configuration record (Matroska {@code CodecPrivate}, the MP4 {@code glbl} box, the bytes of an AVI
     * {@code strf} chunk after the bitmap header), which holds the coding parameters of every frame.
     */
    FFV1(TrackKind.VIDEO, "ffv1"),

    /**
     * PNG video, every frame an independent PNG file: the QuickTime {@code png } sample entry, the AVI and Matroska
     * {@code MPNG} and {@code PNG1} FourCCs, and MP4's {@code mp4v} entry of object type {@code 0x6D}.
     *
     * <p>A packet is one PNG file, signature included; the codec carries no configuration.
     */
    PNG(TrackKind.VIDEO, "png"),

    /**
     * TIFF video, every frame an independent TIFF file: the QuickTime {@code tiff} sample entry and the AVI and
     * Matroska {@code TIFF} FourCC.
     *
     * <p>A packet is one TIFF file whose first image is the frame; the codec carries no configuration.
     */
    TIFF(TrackKind.VIDEO, "tiff"),

    /**
     * QuickTime Animation, the run-length codec of the QuickTime {@code rle } sample entry.
     *
     * <p>A packet is one frame: a key frame codes every row, and a later frame only the pixels that changed, so
     * a packet of fewer than 8 bytes repeats the previous frame. The configuration is the sample description's
     * depth as a big-endian 16-bit number (1, 2, 4 or 8 for palette indices, 16 for 5-5-5 RGB, 24 for RGB, 32 for
     * ARGB, and 33, 34, 36 or 40 for gray indices of 1, 2, 4 or 8 bits), followed, when the description carries
     * a color table, by that table as QuickTime stores it (seed, flags, size and the 8-byte entries). Indices
     * without a color table take the default Macintosh table of their depth.
     */
    QTRLE(TrackKind.VIDEO, "qtrle"),

    /**
     * GoPro CineForm, the wavelet intermediate codec of SMPTE ST 2073 (VC-5) lineage: the QuickTime and Matroska
     * {@code CFHD} sample entry and the AVI {@code CFHD} FourCC.
     *
     * <p>A packet is one coded sample: an intra frame, or the two frames of a group coded together with a temporal
     * wavelet (the first packet of the group holds both, the second is a short marker). The codec carries no
     * configuration.
     */
    CFHD(TrackKind.VIDEO, "cfhd"),

    /**
     * Vidvox HAP, the GPU texture codec: HAP ({@code Hap1}, DXT1), HAP Alpha ({@code Hap5}, DXT5), HAP Q
     * ({@code HapY}, scaled YCoCg in DXT5), HAP Q Alpha ({@code HapM}, HAP Q plus an RGTC1 alpha texture), HAP Alpha
     * Only ({@code HapA}, RGTC1), HAP R ({@code Hap7}, BPTC) and HAP HDR ({@code HapH}, unsigned BPTC float), as
     * QuickTime sample entries and AVI and Matroska FourCCs.
     *
     * <p>A packet is one frame: its sections declare the texture format and the second-stage compression (none,
     * Snappy, or chunks of either). The configuration, when present, is the sample entry type in ASCII.
     */
    HAP(TrackKind.VIDEO, "hap"),

    /**
     * GIF video, the QuickTime {@code gif } sample entry and an animated GIF treated as a video stream.
     *
     * <p>A packet holds the blocks of one frame of a GIF data stream: the first packet starts with the GIF header,
     * logical screen descriptor and global color table, a later packet may start with them too or carry only its
     * graphic control extension and image. A frame is composed over the previous one as the GIF disposal methods
     * say, so a packet that does not start with a header is not a key frame. The codec carries no configuration.
     */
    GIF(TrackKind.VIDEO, "gif"),

    /**
     * Uncompressed video, one frame per packet, laid out as the
     * {@link com.github.auties00.smalt.video.RawVideoFormat} of the track's codec configuration describes
     * (MP4 {@code raw }, {@code 2vuy}, {@code v210} and the other uncompressed sample entries, Matroska
     * {@code V_UNCOMPRESSED}, AVI {@code DIB} and FourCC frames, YUV4MPEG2).
     */
    RAW_VIDEO(TrackKind.VIDEO, "rawvideo"),

    /**
     * Uncompressed video of ISO/IEC 23001-17, the MP4 {@code uncv} sample entry.
     *
     * <p>A packet holds one frame, every frame a key frame, laid out as the configuration describes, and compressed
     * as a whole when the configuration holds a generic compression box ({@code cmpC} of ISO/IEC 23001-17
     * Amendment 2). The configuration is the ISO/IEC 23001-17 boxes of the sample entry, each whole with its box
     * header, in the order the sample entry stores them: the component definition ({@code cmpd}) unless the frame
     * configuration names a profile, the frame configuration ({@code uncC}), and the optional {@code cmpC}, chroma
     * location ({@code cloc}) and other boxes of the standard.
     */
    UNCOMPRESSED_23001_17(TrackKind.VIDEO, "uncv"),

    // TODO: RealVideo 1.0 and G2 decoding: RealNetworks published no specification of these H.263 derivatives (its
    // published decoder specifications cover RealVideo 8 and 9 only) and the only decoder whose source is available
    // is FFmpeg's (LGPL), so no decoder can be written from a permitted source.
    /**
     * RealVideo 1.0 (RealVideo 5), the Matroska {@code V_REAL/RV10} codec.
     *
     * <p>A packet is one frame, the slices of a RealMedia frame combined. The configuration is the
     * {@code real_video_props_t} structure of the Matroska {@code CodecPrivate}, big-endian.
     *
     * <p>No Smalt artifact decodes RealVideo 1.0: RealNetworks has published no specification of the bitstream.
     */
    RV10(TrackKind.VIDEO, "rv10"),

    /**
     * RealVideo G2 (RealVideo 2.0), the Matroska {@code V_REAL/RV20} codec, with packets and configuration as for
     * {@link #RV10}.
     *
     * <p>No Smalt artifact decodes RealVideo G2: RealNetworks has published no specification of the bitstream.
     */
    RV20(TrackKind.VIDEO, "rv20"),

    /**
     * RealVideo 8 (RealVideo 3.0), the Matroska {@code V_REAL/RV30} codec, with packets and configuration as for
     * {@link #RV10}.
     */
    RV30(TrackKind.VIDEO, "rv30"),

    /**
     * RealVideo 9 and 10 (RealVideo 4.0), the Matroska {@code V_REAL/RV40} codec, with packets and configuration as
     * for {@link #RV10}.
     */
    RV40(TrackKind.VIDEO, "rv40"),

    /**
     * Huffyuv, the lossless Huffman codec of the AVI FourCC {@code HFYU}, and its FFmpeg extension FFVHuff
     * ({@code FFVH}).
     *
     * <p>A packet is one frame, every frame a key frame. The configuration is the stream's {@code BITMAPINFOHEADER}
     * followed by its extra data, as AVI and Matroska ({@code V_MS/VFW/FOURCC}) store it: the FourCC tells the two
     * variants apart, the bit count gives the pixel format of a stream without extra data (Huffyuv 1.x, which
     * codes with the built-in tables), and the extra data holds the version, the predictor, the pixel format and the
     * run-length coded Huffman tables of the later versions.
     */
    HUFFYUV(TrackKind.VIDEO, "huffyuv"),

    /**
     * Ut Video, the lossless codec of the AVI FourCCs {@code ULRG}, {@code ULRA}, {@code ULY0}, {@code ULY2},
     * {@code ULY4}, {@code ULH0}, {@code ULH2}, {@code ULH4} (8-bit Huffman), {@code UQY0}, {@code UQY2},
     * {@code UQRG}, {@code UQRA} (10-bit Huffman), and the 8-bit Ut Video Pro of {@code UMY2}, {@code UMY4},
     * {@code UMH2}, {@code UMH4}, {@code UMRG} and {@code UMRA}.
     *
     * <p>A packet is one frame, every frame a key frame. The configuration is the stream's {@code BITMAPINFOHEADER}
     * followed by its extra data, as AVI and Matroska store it: the FourCC gives the pixel format and color matrix,
     * and the extra data the encoder version, the slice count and the compression flags.
     */
    UTVIDEO(TrackKind.VIDEO, "utvideo"),

    /**
     * MagicYUV, the lossless codec of the AVI FourCC {@code MAGY} and its 8 to 12-bit RGB, RGBA, gray and Y'CbCr
     * formats.
     *
     * <p>A packet is one frame, every frame a key frame, starting with the {@code MAGY} frame header. The
     * configuration is the stream's {@code BITMAPINFOHEADER} with its extra data, as AVI and Matroska store it.
     */
    MAGICYUV(TrackKind.VIDEO, "magicyuv"),

    /**
     * Lagarith, the lossless range-coded codec of the AVI FourCC {@code LAGS}.
     *
     * <p>A packet is one frame, every frame a key frame (a frame of zero bytes repeats the previous one). The
     * configuration is the stream's {@code BITMAPINFOHEADER}, as AVI and Matroska store it.
     */
    LAGARITH(TrackKind.VIDEO, "lagarith"),

    /**
     * On2 VP3, the DCT codec Theora derives from: the AVI FourCCs {@code VP30} and {@code VP31} and the QuickTime
     * sample entry {@code VP31}.
     *
     * <p>A packet is one frame, a key frame or an inter frame predicted from the previous frame and the last key
     * frame. A key frame carries the frame size and the quantizer, so the codec needs no configuration; the
     * {@code BITMAPINFOHEADER} of an AVI or Matroska stream is kept as the configuration.
     */
    VP3(TrackKind.VIDEO, "vp3"),

    /**
     * On2 VP4, the successor of VP3: the AVI FourCC {@code VP40}.
     *
     * <p>A packet is one frame, a key frame or an inter frame. The configuration is the stream's
     * {@code BITMAPINFOHEADER}, as AVI and Matroska store it.
     */
    VP4(TrackKind.VIDEO, "vp4"),

    /**
     * On2 TrueMotion VP6: the FLV video codecs 4 (VP6) and 5 (VP6 with an alpha channel) and the AVI FourCCs
     * {@code VP60}, {@code VP61}, {@code VP62}, {@code VP6F} and {@code VP6A}.
     *
     * <p>A packet is one frame as the container stores it, a key frame or an inter frame, and the configuration
     * tells how it is stored: the four ASCII bytes {@code VP6F} for FLV codec 4, whose packets start with the byte
     * that gives the pixels to crop from the right and the bottom of the coded picture; {@code VP6A} for FLV codec
     * 5, whose packets start with that byte and a 24-bit big-endian offset to the alpha frame (a second VP6 frame
     * coding the alpha channel as luma); or the stream's {@code BITMAPINFOHEADER}, whose FourCC tells the same apart
     * ({@code VP6F} and {@code VP6A} packets carry those prefixes, {@code VP60} to {@code VP62} packets are bare
     * VP6 frames).
     */
    VP6(TrackKind.VIDEO, "vp6"),

    /**
     * Cinepak (Radius, SuperMac): the AVI FourCC {@code cvid} and the QuickTime sample entry {@code cvid}.
     *
     * <p>A packet is one frame of vector-quantized strips, a key frame or an inter frame that updates some blocks
     * and codebook entries. The configuration, when the container has one, is the stream's
     * {@code BITMAPINFOHEADER} with its palette; without one the frames are 24-bit color.
     */
    CINEPAK(TrackKind.VIDEO, "cinepak"),

    /**
     * Screen Video, the zlib-compressed block codec of FLV video codec 3 (SWF version 6).
     *
     * <p>A packet is one frame: the block size, the picture size and the blocks, each either zlib-compressed BGR
     * pixels stored bottom up or empty to keep the block of the previous frame. The codec carries no configuration.
     */
    SCREEN_VIDEO(TrackKind.VIDEO, "flashsv"),

    /**
     * Screen Video version 2, FLV video codec 6 (SWF version 8): Screen Video blocks with optional palette
     * coding, zlib priming and image blocks.
     *
     * <p>A packet is one frame. The codec carries no configuration.
     */
    SCREEN_VIDEO_2(TrackKind.VIDEO, "flashsv2"),

    /**
     * Apple Video (Road Pizza), the QuickTime sample entry {@code rpza}: 16-bit RGB of 4x4 blocks.
     *
     * <p>A packet is one frame, a key frame or an inter frame that skips the unchanged blocks. The codec carries no
     * configuration.
     */
    RPZA(TrackKind.VIDEO, "rpza"),

    /**
     * Microsoft RLE, the run-length coded device-independent bitmaps of the Windows {@code BI_RLE8} and
     * {@code BI_RLE4} compressions (AVI compression 1 and 2, FourCC {@code mrle}) and the QuickTime sample entry
     * {@code WRLE}.
     *
     * <p>A packet is one frame, stored bottom up: a key frame codes every row, a later frame may skip pixels with
     * the delta escape. The configuration is the stream's {@code BITMAPINFOHEADER} followed by its palette (the
     * QuickTime depth and color table rewritten as one); a track without one is taken as 8-bit indices of gray
     * levels.
     */
    MSRLE(TrackKind.VIDEO, "msrle"),

    /**
     * Microsoft Video 1 (CRAM), the AVI FourCCs {@code MSVC}, {@code CRAM} and {@code WHAM}: 4x4 blocks of 8-bit
     * palette indices or 15-bit RGB.
     *
     * <p>A packet is one frame, stored bottom up, a key frame or an inter frame that skips blocks. The
     * configuration is the stream's {@code BITMAPINFOHEADER} followed by its palette; a track without one is
     * 16-bit.
     */
    MSVIDEO1(TrackKind.VIDEO, "msvideo1"),

    /**
     * Apple Intermediate Codec, the QuickTime sample entry {@code icod}: intra-coded 8-bit 4:2:0 editing video.
     *
     * <p>A packet is one frame, every frame a key frame. The codec carries no configuration. Its tracks demux and
     * remux (MOV, Matroska {@code V_QUICKTIME}, AVI {@code icod}), but no Smalt artifact decodes it: Apple has
     * published no specification of the bitstream.
     */
    AIC(TrackKind.VIDEO, "aic"),

    /**
     * Apple Pixlet, the wavelet codec of the QuickTime sample entry {@code pxlt}.
     *
     * <p>A packet is one frame, every frame a key frame. The codec carries no configuration. Its tracks demux and
     * remux (MOV, Matroska {@code V_QUICKTIME}, AVI {@code pxlt}), but no Smalt artifact decodes it: Apple has
     * published no specification of the bitstream.
     */
    PIXLET(TrackKind.VIDEO, "pixlet"),

    /**
     * Canopus HQ and HQA (HQ with alpha), the intra-frame editing codecs of the AVI FourCC {@code CUVC}.
     *
     * <p>A packet is one frame, every frame a key frame. The configuration is the stream's
     * {@code BITMAPINFOHEADER}, as AVI and Matroska store it. Its tracks demux and remux between AVI and Matroska,
     * but no Smalt artifact decodes it: Canopus (Grass Valley) has published no specification of the bitstream.
     */
    CANOPUS_HQ(TrackKind.VIDEO, "hq_hqa"),

    /**
     * Canopus HQX, the 10-bit intra-frame editing codec of the AVI FourCC {@code CHQX}.
     *
     * <p>A packet is one frame, every frame a key frame. The configuration is the stream's
     * {@code BITMAPINFOHEADER}, as AVI and Matroska store it. Its tracks demux and remux between AVI and Matroska,
     * but no Smalt artifact decodes it: Canopus (Grass Valley) has published no specification of the bitstream.
     */
    CANOPUS_HQX(TrackKind.VIDEO, "hqx"),

    /**
     * NotchLC, Notch's GPU-decoded intermediate codec, the QuickTime sample entry {@code nclc} and the Video for
     * Windows FourCC {@code nlc1}.
     *
     * <p>A packet is one frame, every frame a key frame. The codec carries no configuration. Its tracks demux and
     * remux (MOV, and the FourCC {@code nlc1} in AVI and Matroska), but no Smalt artifact decodes it: Notch has
     * published no specification of the bitstream.
     */
    NOTCHLC(TrackKind.VIDEO, "notchlc"),

    /**
     * A video codec the demuxer could not identify.
     */
    UNKNOWN_VIDEO(TrackKind.VIDEO, "unknown video"),

    /**
     * MPEG-4 Advanced Audio Coding (any object type; the codec configuration tells which).
     */
    AAC(TrackKind.AUDIO, "aac"),

    /**
     * MPEG-1/2/2.5 Audio Layer III.
     */
    MP3(TrackKind.AUDIO, "mp3"),

    /**
     * MPEG-1/2 Audio Layer I or II.
     */
    MP2(TrackKind.AUDIO, "mp2"),

    /**
     * Opus.
     */
    OPUS(TrackKind.AUDIO, "opus"),

    /**
     * Vorbis.
     */
    VORBIS(TrackKind.AUDIO, "vorbis"),

    /**
     * Free Lossless Audio Codec.
     */
    FLAC(TrackKind.AUDIO, "flac"),

    /**
     * Apple Lossless Audio Codec.
     */
    ALAC(TrackKind.AUDIO, "alac"),

    /**
     * Adaptive Multi-Rate narrowband speech.
     */
    AMR_NB(TrackKind.AUDIO, "amr-nb"),

    /**
     * Adaptive Multi-Rate wideband speech.
     */
    AMR_WB(TrackKind.AUDIO, "amr-wb"),

    /**
     * Xiph.Org Speex speech.
     *
     * <p>A packet holds the number of frames the configuration declares. The configuration is the 80-byte
     * {@code "Speex   "} identification header, which gives the sampling rate, channel count, frame size and frames
     * per packet. A track without one carries Speex as FLV does: mono, of the mode of its sampling rate, each packet
     * holding as many frames as it codes.
     */
    SPEEX(TrackKind.AUDIO, "speex"),

    /**
     * WavPack lossless, hybrid lossy, floating-point and DSD audio.
     *
     * <p>A packet holds one frame of every channel: either the complete WavPack blocks of a {@code .wv} file, each
     * starting with its 32-byte {@code "wvpk"} header (with any blocks without audio around them), or the blocks as
     * Matroska ({@code A_WAVPACK4}) stores them,
     * without the header: the block's sample count, then the flags and checksum of each block (and its size when
     * the frame has several blocks) before its metadata. The configuration is the stream version in two
     * little-endian bytes when the packets have no headers, and is absent otherwise. The correction data of a hybrid
     * stream travels as the packet's side data: the complete correction blocks under {@code "wavpack:correction"},
     * or the Matroska {@code BlockAdditional} of {@code BlockAddID} 1.
     */
    WAVPACK(TrackKind.AUDIO, "wavpack"),

    /**
     * Monkey's Audio lossless audio ({@code .ape}), file versions 3.80 to 3.99 and 3.990 onward, integer samples of
     * 8, 16, 24 and 32 bits and 32-bit floating-point samples.
     *
     * <p>A packet is one frame: the number of samples per channel the frame codes and the number of bits (0 to 31)
     * that precede the frame's first bit in the data that follows, as two 32-bit little-endian integers, then the
     * frame data (read as little-endian 32-bit words). For versions after 3.80 the data starts at the 32-bit
     * word, counted from the start of the audio data, that holds the frame's first byte; for 3.80 and earlier it
     * starts at the frame's seek byte and the bit count comes from the file's seek bit table. The data runs to the
     * next frame's start plus a few bytes, which the decoder may read past the frame. The configuration is the
     * file's header from its {@code "MAC "} magic: the descriptor and header of version 3.98 and later, or the
     * header of earlier versions.
     */
    APE(TrackKind.AUDIO, "ape"),

    /**
     * Musepack stream version 7 ({@code .mpc}, magic {@code "MP+"}).
     *
     * <p>A packet is one frame of 1152 samples per channel: one byte giving the position (0 to 31, from the most
     * significant bit) of the frame's first bit in its first 32-bit word, then the little-endian 32-bit words that
     * hold the frame from its 20-bit length field on, and, for the stream's last frame, the 11-bit count of its
     * samples that follows it. The configuration is the 28-byte stream header from the {@code "MP+"} magic. A frame
     * depends on the frames before it, so decoding from a later frame converges after a few frames. Packet timestamps
     * count output samples: the decoder drops the first 481 samples, the delay of its synthesis filter bank.
     */
    MUSEPACK7(TrackKind.AUDIO, "musepack7"),

    /**
     * Musepack stream version 8 ({@code .mpc}, magic {@code "MPCK"}).
     *
     * <p>A packet is the payload of one audio packet ({@code "AP"}) of the stream: its frames of 1152 samples per
     * channel, the first coded without reference to earlier frames. The configuration is the payload of the stream
     * header packet ({@code "SH"}). Packet timestamps count output samples: the decoder drops the first 481 samples,
     * the delay of its synthesis filter bank, and the stream's leading silence the header declares.
     */
    MUSEPACK8(TrackKind.AUDIO, "musepack8"),

    /**
     * Uncompressed 1-bit DSD (Direct Stream Digital) audio, eight samples per byte with the oldest in the least
     * significant bit, the bytes of every channel interleaved one by one.
     *
     * <p>The track's sample rate is the DSD rate (2822400 Hz for DSD64), its time base counts DSD samples and a
     * packet's duration is the number of DSD samples per channel it holds, which may be fewer than its bytes hold
     * when the stream's last bytes are padding. The track has no configuration.
     */
    DSD_LSBF(TrackKind.AUDIO, "dsd_lsbf"),

    /**
     * Uncompressed 1-bit DSD audio, eight samples per byte with the oldest in the most significant bit, the bytes of
     * every channel interleaved one by one: the sound data of a DSDIFF ({@code .dff}) file.
     *
     * <p>Packets and the track are as for {@link #DSD_LSBF}.
     */
    DSD_MSBF(TrackKind.AUDIO, "dsd_msbf"),

    /**
     * Uncompressed 1-bit DSD audio, eight samples per byte with the oldest in the least significant bit, each packet
     * holding an equal block of bytes of every channel, one channel after the other: the sound data of a DSF
     * ({@code .dsf}) file of 1 bit per sample.
     *
     * <p>Packets and the track are otherwise as for {@link #DSD_LSBF}.
     */
    DSD_LSBF_PLANAR(TrackKind.AUDIO, "dsd_lsbf_planar"),

    /**
     * Uncompressed 1-bit DSD audio, eight samples per byte with the oldest in the most significant bit, each packet
     * holding an equal block of bytes of every channel, one channel after the other: the sound data of a DSF
     * ({@code .dsf}) file of 8 bits per sample.
     *
     * <p>Packets and the track are otherwise as for {@link #DSD_LSBF}.
     */
    DSD_MSBF_PLANAR(TrackKind.AUDIO, "dsd_msbf_planar"),

    /**
     * DST (Direct Stream Transfer), the lossless coding of DSD of ISO/IEC 14496-3 subpart 10 and of Super Audio CD.
     *
     * <p>A packet is one DST frame, 1/75 s of every channel ({@code sampleRate / 75} DSD samples per channel), which
     * may also be a frame of plain DSD (interleaved, most significant bit first) as the coding allows. The track's
     * sample rate is the DSD rate and its time base counts DSD samples. The configuration is the MPEG-4
     * {@code AudioSpecificConfig} (audio object type 35) of an MP4 track, whose {@code DSDDST_Coded} flag, when
     * clear, makes every packet plain DSD; DSDIFF tracks carry none.
     */
    DST(TrackKind.AUDIO, "dst"),

    /**
     * MPEG-4 CELP speech, audio object types 8 (CELP) and 24 (ER CELP) of ISO/IEC 14496-3 subpart 3: 8 kHz narrowband
     * and 16 kHz wideband speech, with bitrate and bandwidth scalable enhancement layers.
     *
     * <p>A packet is one access unit of one elementary stream: a frame of 10 to 40 milliseconds of the base layer, or
     * of one enhancement layer, which an MP4 file carries in a track of its own. The configuration is the MPEG-4
     * {@code AudioSpecificConfig} with its {@code CelpSpecificConfig} or {@code ErrorResilientCelpSpecificConfig}.
     */
    CELP(TrackKind.AUDIO, "celp"),

    /**
     * MPEG-4 TwinVQ, audio object types 7 (TwinVQ) and 21 (ER TwinVQ) of ISO/IEC 14496-3 subpart 4: transform coded
     * audio at low bitrates, mono or stereo, with scalable layers.
     *
     * <p>A packet is one access unit of one elementary stream: a frame of 1024 or 960 samples per channel of the base
     * layer or of one scalable layer, which an MP4 file carries in a track of its own. The configuration is the MPEG-4
     * {@code AudioSpecificConfig} with its {@code GASpecificConfig}.
     */
    TWINVQ(TrackKind.AUDIO, "twinvq"),

    /**
     * MPEG-4 HVXC parametric speech, audio object types 9 (HVXC) and 25 (ER HVXC) of ISO/IEC 14496-3 subpart 2: 8 kHz
     * speech at 2 and 4 kbit/s, fixed or variable rate, with a 2 kbit/s enhancement layer over a 2 kbit/s base layer.
     *
     * <p>A packet is one access unit of one elementary stream: a 20 millisecond frame of the base layer or of the
     * enhancement layer, which an MP4 file carries in a track of its own. The configuration is the MPEG-4
     * {@code AudioSpecificConfig} with its {@code HvxcSpecificConfig} or {@code ErrorResilientHvxcSpecificConfig}.
     */
    HVXC(TrackKind.AUDIO, "hvxc"),

    /**
     * Sony ATRAC9, the audio of the PlayStation Vita and PlayStation 4 ({@code .at9} files): a WAVE
     * {@code WAVEFORMATEXTENSIBLE} sub-format, GUID {@code 47E142D2-36BA-4D8D-88FC-61654F8C836C}.
     *
     * <p>A packet holds one or more whole superframes, each of the size the configuration gives and of one, two, four
     * or eight frames of 64, 128 or 256 samples. The configuration is the 4-byte ATRAC9 configuration word, which
     * starts with {@code 0xFE} and gives the sampling rate, the channel configuration, the frame size and the frames
     * per superframe.
     */
    ATRAC9(TrackKind.AUDIO, "atrac9"),

    /**
     * Sony ATRAC (ATRAC1), the audio of the MiniDisc: the Matroska {@code A_ATRAC/AT1} codec, which has no
     * configuration.
     *
     * <p>The containers read and write the stream, but no Smalt artifact decodes it.
     */
    ATRAC1(TrackKind.AUDIO, "atrac1"),

    /**
     * Windows Media Audio 1 (WMA version 1), {@code WAVEFORMATEX} format tag {@code 0x0160}.
     *
     * <p>A packet holds one or more codec packets of the stream's block alignment ({@code nBlockAlign} bytes), each
     * coding one frame, or, when the stream uses the bit reservoir, a sequence of frames whose last may continue
     * into the next codec packet. The configuration is the stream's whole {@code WAVEFORMATEX} structure,
     * little-endian, as ASF, AVI and Matroska ({@code A_MS/ACM}) store it: the format tag, the channel count, the
     * sampling rate, the average bytes per second, the block alignment, the bits per sample, {@code cbSize} and the
     * {@code cbSize} codec-specific bytes that follow, whose flags select the stream's coding tools.
     */
    WMA_V1(TrackKind.AUDIO, "wmav1"),

    /**
     * Windows Media Audio 2 (WMA version 2, the "Windows Media Audio 7, 8 and 9" standard codec),
     * {@code WAVEFORMATEX} format tag {@code 0x0161}.
     *
     * <p>Packets and the configuration are as for {@link #WMA_V1}.
     */
    WMA_V2(TrackKind.AUDIO, "wmav2"),

    // TODO: WMA Professional, WMA Lossless and WMA Voice decoding: Microsoft publishes no specification of these
    // bitstreams, and the only decoders besides Microsoft's own (FFmpeg and its derivatives) are LGPL or GPL, so no
    // decoder can be written from a permitted source.
    /**
     * Windows Media Audio 9 Professional (WMA Pro), {@code WAVEFORMATEX} format tag {@code 0x0162}.
     *
     * <p>The configuration is the stream's whole {@code WAVEFORMATEX} structure, as for {@link #WMA_V1}. The
     * containers read the stream, but no Smalt artifact decodes it.
     */
    WMA_PRO(TrackKind.AUDIO, "wmapro"),

    /**
     * Windows Media Audio 9 Lossless, {@code WAVEFORMATEX} format tag {@code 0x0163}.
     *
     * <p>The configuration is the stream's whole {@code WAVEFORMATEX} structure, as for {@link #WMA_V1}. The
     * containers read the stream, but no Smalt artifact decodes it.
     */
    WMA_LOSSLESS(TrackKind.AUDIO, "wmalossless"),

    /**
     * Windows Media Audio 9 Voice, {@code WAVEFORMATEX} format tag {@code 0x000A}.
     *
     * <p>The configuration is the stream's whole {@code WAVEFORMATEX} structure, as for {@link #WMA_V1}. The
     * containers read the stream, but no Smalt artifact decodes it.
     */
    WMA_VOICE(TrackKind.AUDIO, "wmavoice"),

    /**
     * Dolby Digital (AC-3).
     */
    AC3(TrackKind.AUDIO, "ac3"),

    /**
     * Dolby Digital Plus (E-AC-3).
     */
    EAC3(TrackKind.AUDIO, "eac3"),

    /**
     * DTS Coherent Acoustics (ETSI TS 102 114), including DTS-HD frames, whose extension substream follows the core
     * frame.
     *
     * <p>A packet is one frame in the 16-bit big-endian form, which starts with the sync word {@code 0x7FFE8001}.
     * The track has no configuration.
     */
    DTS(TrackKind.AUDIO, "dts"),

    /**
     * Dolby TrueHD.
     *
     * <p>A packet is one access unit; the units that open with a major sync are the key frames. The track has no
     * configuration.
     */
    TRUEHD(TrackKind.AUDIO, "truehd"),

    /**
     * Immersive Audio Bitstream (IAB, SMPTE ST 2098-2), the object-based sound of IMF track files (SMPTE
     * ST 2067-201) and D-Cinema packages.
     *
     * <p>A packet is one IA frame, its preamble included, as an MXF edit unit stores it: the sound of one frame of
     * the picture's edit rate. The codec carries no configuration; the track's sampling rate is that of the frame.
     */
    IAB(TrackKind.AUDIO, "iab"),

    /**
     * Uncompressed signed 16-bit little-endian PCM.
     */
    PCM_S16LE(TrackKind.AUDIO, "pcm_s16le"),

    /**
     * Uncompressed signed 16-bit big-endian PCM.
     */
    PCM_S16BE(TrackKind.AUDIO, "pcm_s16be"),

    /**
     * Uncompressed signed 24-bit little-endian PCM, packed in three bytes.
     */
    PCM_S24LE(TrackKind.AUDIO, "pcm_s24le"),

    /**
     * Uncompressed signed 24-bit big-endian PCM, packed in three bytes.
     */
    PCM_S24BE(TrackKind.AUDIO, "pcm_s24be"),

    /**
     * Uncompressed signed 32-bit little-endian PCM.
     */
    PCM_S32LE(TrackKind.AUDIO, "pcm_s32le"),

    /**
     * Uncompressed signed 32-bit big-endian PCM.
     */
    PCM_S32BE(TrackKind.AUDIO, "pcm_s32be"),

    /**
     * Uncompressed signed 64-bit little-endian PCM.
     */
    PCM_S64LE(TrackKind.AUDIO, "pcm_s64le"),

    /**
     * Uncompressed signed 64-bit big-endian PCM.
     */
    PCM_S64BE(TrackKind.AUDIO, "pcm_s64be"),

    /**
     * Uncompressed 32-bit little-endian IEEE float PCM.
     */
    PCM_F32LE(TrackKind.AUDIO, "pcm_f32le"),

    /**
     * Uncompressed 32-bit big-endian IEEE float PCM.
     */
    PCM_F32BE(TrackKind.AUDIO, "pcm_f32be"),

    /**
     * Uncompressed 64-bit little-endian IEEE float PCM.
     */
    PCM_F64LE(TrackKind.AUDIO, "pcm_f64le"),

    /**
     * Uncompressed 64-bit big-endian IEEE float PCM.
     */
    PCM_F64BE(TrackKind.AUDIO, "pcm_f64be"),

    /**
     * Uncompressed unsigned 8-bit PCM.
     */
    PCM_U8(TrackKind.AUDIO, "pcm_u8"),

    /**
     * Uncompressed signed 8-bit PCM.
     */
    PCM_S8(TrackKind.AUDIO, "pcm_s8"),

    /**
     * ITU-T G.711 A-law.
     */
    PCM_ALAW(TrackKind.AUDIO, "pcm_alaw"),

    /**
     * ITU-T G.711 mu-law.
     */
    PCM_MULAW(TrackKind.AUDIO, "pcm_mulaw"),

    /**
     * IMA ADPCM (the DVI ADPCM of the IMA Digital Audio Focus recommendation) in the block layout of Microsoft's
     * WAVE format {@code 0x0011}, with codes of 2, 3, 4 or 5 bits, the track's
     * {@link AudioTrack#bitsPerSample() bitsPerSample} (4 when it is 0).
     *
     * <p>A packet is one block, which decodes on its own: for each channel a four-byte header (the first sample as a
     * signed 16-bit little-endian integer, the step index from 0 to 88 and a zero byte), then the codes of the other
     * samples in groups of four bytes of one channel each, one group of every channel in turn. The codes of a
     * channel are a bit stream through its groups, each code taken from the least significant bits of what remains
     * of a byte (for 4-bit codes, the low nibble of each byte first, eight samples per group). A block of {@code B}
     * bytes, {@code C} channels and {@code N}-bit codes, {@code B - 4C} a multiple of {@code 4C}, codes
     * {@code 1 + floor(8 * (B - 4C) / (C * N))} samples per channel; the bits after the last whole code are
     * padding. The packets of a stream have one size, except the last, which may be shorter. The track has no
     * configuration.
     */
    ADPCM_IMA_WAV(TrackKind.AUDIO, "adpcm_ima_wav"),

    /**
     * Microsoft ADPCM, WAVE format {@code 0x0002}, 4 bits per sample.
     *
     * <p>A packet is one block, which decodes on its own: the predictor index of each channel (one byte), the initial
     * quantization delta of each channel, the second sample of each channel and the first sample of each channel
     * (signed 16-bit little-endian integers), then the codes of the other samples, one sample of every channel in
     * turn, the high nibble of each byte first. A block of {@code B} bytes and {@code C} channels codes
     * {@code 2 + 2 * (B - 7C) / C} samples per channel. The packets of a stream have one size, except the last,
     * which may be shorter. The configuration, when present, is what an {@code ADPCMWAVEFORMAT} stores after its
     * {@code cbSize} field: {@code wSamplesPerBlock}, {@code wNumCoef} and {@code wNumCoef} pairs of predictor
     * coefficients, as 16-bit little-endian integers; without one, the predictors are the seven standard pairs.
     */
    ADPCM_MS(TrackKind.AUDIO, "adpcm_ms"),

    /**
     * ETSI GSM 06.10 full-rate speech in Microsoft's packing, WAVE format {@code 0x0031}: one channel, usually at
     * 8 kHz.
     *
     * <p>A packet holds one or more 65-byte blocks, each two 20 ms frames of 260 bits (320 samples per block)
     * packed from the least significant bit of each byte, the second frame starting in the middle of the 33rd byte.
     * The track has no configuration.
     */
    GSM_MS(TrackKind.AUDIO, "gsm_ms"),

    /**
     * ITU-T G.722 sub-band ADPCM: one channel, at 16 kHz (also where RTP declares a clock rate of 8 kHz).
     *
     * <p>A packet is any number of bytes, each coding two samples: the 2-bit code of the higher sub-band in its top
     * bits and the 6-bit code of the lower sub-band below them (the 64 kbit/s mode; the 56 and 48 kbit/s modes leave
     * the lowest one or two bits to auxiliary data). The track has no configuration.
     */
    ADPCM_G722(TrackKind.AUDIO, "adpcm_g722"),

    /**
     * ITU-T G.726 ADPCM: one channel, usually at 8 kHz, with codes of 2, 3, 4 or 5 bits (16, 24, 32 and 40 kbit/s
     * at 8 kHz), the track's {@link AudioTrack#bitsPerSample() bitsPerSample}.
     *
     * <p>A packet holds the codes of consecutive samples packed from the most significant bit of each byte (the
     * packing of ITU-T I.366.2 and of WAVE format {@code 0x0045}). Every packet but the last ends on a byte boundary
     * after a whole number of codes: any number of bytes for 2 and 4-bit codes, a multiple of 3 or 5 bytes (8 codes)
     * for 3 and 5-bit codes. The track has no configuration.
     */
    ADPCM_G726(TrackKind.AUDIO, "adpcm_g726"),

    /**
     * ITU-T G.726 ADPCM with its codes packed from the least significant bit of each byte: the RTP payloads
     * {@code G726-16}, {@code G726-24}, {@code G726-32} and {@code G726-40} of RFC 3551 (section 4.5.4). One channel,
     * usually at 8 kHz, with codes of 2, 3, 4 or 5 bits, the track's {@link AudioTrack#bitsPerSample() bitsPerSample}.
     *
     * <p>A packet holds the codes of consecutive samples as {@link #ADPCM_G726} does, but the first code of a byte
     * is in its least significant bits, and a code that crosses a byte boundary continues from the least significant
     * bit of the next byte. Every packet but the last ends on a byte boundary after a whole number of codes. The
     * track has no configuration.
     */
    ADPCM_G726LE(TrackKind.AUDIO, "adpcm_g726le"),

    /**
     * IMA ADPCM in Apple's QuickTime layout ({@code ima4}), 4 bits per sample, the AIFF-C and QuickTime
     * {@code ima4} compression type.
     *
     * <p>A packet holds one or more frames of 34 bytes per channel, the channels of a frame one after the other:
     * a two-byte big-endian header (the predictor's top nine bits and the 7-bit step index), then the codes of 64
     * samples, the low nibble of each byte first. A frame continues the predictor of the channel's previous frame
     * when its header matches that predictor's top nine bits and step index, and restarts from the header
     * otherwise. The track has no configuration.
     */
    ADPCM_IMA_QT(TrackKind.AUDIO, "adpcm_ima_qt"),

    /**
     * Yamaha ADPCM (the ADPCM of the Yamaha YMZ280B and its relatives), WAVE format {@code 0x0020}: one or two
     * channels of 4-bit codes.
     *
     * <p>A packet is any number of bytes, each coding two samples of one channel (the low nibble first) or one
     * sample of each of two channels (the first channel in the low nibble). The decoder state (each channel's signal
     * and step size, 0 and 127 at the start) continues from the start of the stream to its end, so a stream decodes
     * only from its first packet. The track has no configuration.
     */
    ADPCM_YAMAHA(TrackKind.AUDIO, "adpcm_yamaha"),

    /**
     * The ADPCM of the SWF file format specification (Flash), FLV sound format 1: one or two channels with codes of
     * 2, 3, 4 or 5 bits, at 5512, 11025, 22050 or 44100 Hz.
     *
     * <p>A packet is one {@code ADPCMSOUNDDATA} bit stream, read from the most significant bit of each byte, which
     * decodes on its own: the code size less two in two bits, then packets of 4096 samples per channel, each the
     * first sample (16 bits, signed) and the 6-bit step index of every channel, then 4095 codes of every channel
     * in turn; the last packet may be shorter, and the bits after its last whole sample of every channel are
     * padding. The track has no configuration.
     */
    ADPCM_SWF(TrackKind.AUDIO, "adpcm_swf"),

    /**
     * Nellymoser Asao, the speech and music codec of Flash: FLV sound formats 4 (16 kHz), 5 (8 kHz) and 6 (the rate
     * of the tag's {@code SoundRate} field, 5512, 11025, 22050 or 44100 Hz), always one channel.
     *
     * <p>A packet holds whole blocks of 64 bytes, each coding 256 samples: a 6-bit initial band energy and 22 5-bit
     * energy deltas of the 23 bands, then two halves of 198 bits of spectral coefficients, whose bit allocation the
     * decoder derives from the energies, each half the input of a 256-sample inverse MDCT that overlaps the previous
     * half. Bits are read from the least significant bit of each byte. The track has no configuration.
     */
    NELLYMOSER(TrackKind.AUDIO, "nellymoser"),

    /**
     * Bluetooth SBC, the low-complexity sub-band codec of the Advanced Audio Distribution Profile (A2DP, Appendix B)
     * and, as mSBC, of the wide-band speech of the Hands-Free Profile (HFP, Appendix A): one or two channels at 16,
     * 32, 44.1 or 48 kHz.
     *
     * <p>A packet holds one or more whole frames, each self-describing: a frame starts with the syncword {@code 0x9C}
     * and a header giving the sampling rate, the 4, 8, 12 or 16 blocks, the channel mode (mono, dual channel, stereo
     * or joint stereo), the bit allocation method, the 4 or 8 sub-bands and the bitpool, or with the mSBC syncword
     * {@code 0xAD}, which fixes 16 kHz mono, 15 blocks of 8 sub-bands, loudness allocation and a bitpool of 26 (57-byte
     * frames of 120 samples). The header's CRC-8 covers its fields, the joint-stereo flags and the scale factors. An
     * A2DP RTP payload is its 1-byte media payload header followed by such frames; the packet is the frames alone. The
     * track has no configuration.
     */
    SBC(TrackKind.AUDIO, "sbc"),

    // TODO: aptX and aptX HD decoding and encoding: Qualcomm published no specification of either bitstream, and the
    // only implementations whose source is available are FFmpeg's and its derivatives libopenaptx and libfreeaptx
    // (GPL/LGPL) and openaptx, whose terms forbid compiling and redistributing it, so no codec can be written from a
    // permitted source.
    /**
     * aptX (apt-X), the Bluetooth A2DP vendor codec of Qualcomm (vendor 0x004F, codec 0x0001): two channels at 16,
     * 32, 44.1 or 48 kHz, four 16-bit-sample sub-bands of ADPCM per channel at a fixed 4:1 ratio.
     *
     * <p>A packet holds whole codewords, 4 bytes for every 4 samples of the two channels (a 16-bit codeword per
     * channel, big-endian), a stream starting with the synchronization the codewords' parity bits carry. The track
     * has no configuration.
     *
     * <p>No Smalt artifact decodes or encodes aptX.
     */
    APTX(TrackKind.AUDIO, "aptx"),

    /**
     * aptX HD, the 24-bit variant of {@link #APTX} (Qualcomm vendor codec 0x0024): two channels, 6 bytes for every 4
     * samples of the two channels (a 24-bit codeword per channel, big-endian). The track has no configuration.
     *
     * <p>No Smalt artifact decodes or encodes aptX HD.
     */
    APTX_HD(TrackKind.AUDIO, "aptx_hd"),

    /**
     * Bluetooth LC3, the Low Complexity Communication Codec of LE Audio (Bluetooth LC3 specification 1.0, also ETSI TS
     * 103 634 LC3plus at its 2.5 and 5 ms frame durations and in its high-resolution mode): 8, 16, 24, 32 or 48 kHz
     * (48 and 96 kHz in the high-resolution mode), frames of 2.5, 5, 7.5 or 10 ms coded at a fixed size of 20 to
     * 400 bytes (625 in the high-resolution mode) per channel.
     *
     * <p>A packet holds one frame of each channel, in channel order, the packet's bytes shared among them as evenly as
     * possible (the first channels taking one byte more, as liblc3's tools share them), or, when the configuration
     * gives the size of a frame, one or more blocks of frames of that size. A frame does not describe itself: the
     * configuration is the {@code Codec_Specific_Configuration} of the Bluetooth Basic Audio Profile, a sequence of
     * length-type-value structures (a length byte counting the type and value, a type byte, a little-endian value):
     * {@code 0x01} the sampling frequency (1 for 8 kHz, 3 for 16 kHz, 5 for 24 kHz, 6 for 32 kHz, 8 for 48 kHz, 10
     * for 96 kHz), {@code 0x02} the frame duration (0 for 7.5 ms, 1 for 10 ms), {@code 0x03} the audio channel
     * allocation (a 32-bit location mask), {@code 0x04} the octets per codec frame (16 bits) and {@code 0x05} the codec
     * frame blocks per SDU. A missing frame duration is 10 ms. Smalt adds two types of its own for what the profile
     * cannot express: {@code 0xF0} the frame duration in units of 10 microseconds (16 bits: 250, 500, 750 or 1000) and
     * {@code 0xF1} the high-resolution mode (one byte, nonzero for on).
     */
    LC3(TrackKind.AUDIO, "lc3"),

    // TODO: Codec 2 decoding and encoding: the codec is defined only by its reference implementation, whose source,
    // quantizer codebooks included, is under the LGPL, so no codec can be written from a permitted source.
    /**
     * Codec 2, David Rowe's open-source low-bitrate speech codec: 8 kHz mono in its modes of 3200, 2400, 1600, 1400,
     * 1300, 1200, 700C, 450 and 450PWB bit/s.
     *
     * <p>A packet holds one or more whole frames of the mode's size (8 bytes of 160 samples at 3200 bit/s, for
     * example), the bits packed from the most significant bit of each byte and the last byte of a frame padded. The
     * configuration is the 4 bytes that follow the magic of a {@code .c2} file: the major and minor version of the
     * format, the mode (0 for 3200, 1 for 2400, 2 for 1600, 3 for 1400, 4 for 1300, 5 for 1200, 8 for 700C, 10 for 450
     * and 11 for 450PWB) and the flags.
     *
     * <p>No Smalt artifact decodes or encodes Codec 2.
     */
    CODEC2(TrackKind.AUDIO, "codec2"),

    /**
     * ETSI GSM 06.10 full-rate speech in its 33-byte frames: one channel, usually at 8 kHz, the AIFF-C
     * {@code GSM } and QuickTime {@code agsm} compression types and the RTP payload of RFC 3551.
     *
     * <p>A packet holds one or more frames of 160 samples, each the four-bit signature {@code 0xD} followed by the
     * 260 bits of the frame's parameters from the most significant bit of each byte. The track has no
     * configuration.
     */
    GSM(TrackKind.AUDIO, "gsm"),

    /**
     * Apple's Macintosh Audio Compression/Expansion at 3:1, the AIFF-C and QuickTime {@code MAC3} compression
     * type: two bytes for every six 8-bit samples of a channel.
     *
     * <p>A packet holds whole frames of two bytes per channel, the channels of a frame one after the other, six
     * samples of every channel: each byte gives three samples, from its low three bits, its next two and its top
     * three. The track has no configuration.
     */
    MACE3(TrackKind.AUDIO, "mace3"),

    /**
     * Apple's Macintosh Audio Compression/Expansion at 6:1, the AIFF-C and QuickTime {@code MAC6} compression
     * type: one byte for every six 8-bit samples of a channel.
     *
     * <p>A packet holds whole frames of one byte per channel, the channels of a frame one after the other, six
     * samples of every channel: the byte's top three bits, its next two and its low three give two samples each.
     * The track has no configuration.
     */
    MACE6(TrackKind.AUDIO, "mace6"),

    /**
     * Internet Low Bitrate Codec speech (RFC 3951): one channel at 8 kHz, the Core Audio {@code ilbc} format.
     *
     * <p>A packet holds one frame: 38 bytes coding 160 samples in the 20 ms mode, or 50 bytes coding 240 samples in
     * the 30 ms mode, so its size gives the mode. The track has no configuration.
     */
    ILBC(TrackKind.AUDIO, "ilbc"),

    /**
     * Meridian Lossless Packing, the lossless audio of DVD-Audio: the Matroska {@code A_MLP} codec.
     *
     * <p>A packet is one access unit; the units that open with a major sync are the key frames. The track has no
     * configuration.
     */
    MLP(TrackKind.AUDIO, "mlp"),

    /**
     * The True Audio lossless codec (TTA1) of {@code .tta} files, the Matroska {@code A_TTA1} codec.
     *
     * <p>A packet is one TTA frame with its CRC-32, without the file header and seek table: 256/245 of a second of
     * samples (the sample rate times 256, divided by 245 and rounded down), fewer in the stream's last frame. The
     * configuration, when the track has one, is the 22-byte {@code "TTA1"} file header (the format, channel count,
     * sample size, sample rate, length in samples and the header's CRC-32, little-endian); a track without one takes
     * those from the track. Frames are coded independently.
     */
    TTA(TrackKind.AUDIO, "tta"),

    /**
     * Shorten lossless audio ({@code .shn}, magic {@code "ajkg"}), stream versions 0 to 3.
     *
     * <p>A packet is one block of every channel together with the commands before them that change the block size or
     * the bit shift or carry verbatim bytes: one byte giving the position (0 to 7, from the most significant bit) of
     * the packet's first bit in the next byte, then the bytes that hold the packet's bits, the last byte padded with
     * the bits that follow. The configuration is the stream's start from the {@code "ajkg"} magic through the byte
     * that holds the last bit of the header (the version, the file type, the channel count, the block size, the
     * prediction order, the mean count and the skipped bytes). A block's prediction continues from the blocks before
     * it, so decoding starts at the stream's first packet.
     */
    SHORTEN(TrackKind.AUDIO, "shorten"),

    // TODO: RealAudio decoding (1.0, 2.0, Cook, Sipro, Lossless): RealNetworks published no specification of these
    // bitstreams; 2.0 differs from ITU-T G.728 in undocumented ways, the Helix DNA sources are under the RPSL/RCSL
    // (not a permitted licence), the only permissive Cook decoder (oxideav-cook 0.0.3) still lacks its envelope and
    // coupling codebooks, and every other decoder is FFmpeg's (LGPL) or derived from it, so no decoder can be written
    // from a permitted source.
    /**
     * RealAudio 1.0 (14.4 kbit/s), the Matroska {@code A_REAL/14_4} codec, also written {@code A_REAL/LPCJ} after
     * its RealMedia FourCC {@code lpcJ}.
     *
     * <p>A packet is one block of the RealMedia stream. The configuration is the {@code real_audio_v4_props_t} or
     * {@code real_audio_v5_props_t} structure of the Matroska {@code CodecPrivate}, big-endian.
     *
     * <p>The containers read and write the RealAudio codecs, but no Smalt artifact decodes them.
     */
    RA_144(TrackKind.AUDIO, "ra_144"),

    /**
     * RealAudio 2.0 (28.8 kbit/s), the Matroska {@code A_REAL/28_8} codec, with packets and configuration as for
     * {@link #RA_144}.
     */
    RA_288(TrackKind.AUDIO, "ra_288"),

    /**
     * RealAudio Cook (Gecko), the Matroska {@code A_REAL/COOK} codec, with packets and configuration as for
     * {@link #RA_144}.
     */
    COOK(TrackKind.AUDIO, "cook"),

    /**
     * The Sipro voice codec of RealAudio, the Matroska {@code A_REAL/SIPR} codec, with packets and configuration as
     * for {@link #RA_144}.
     */
    SIPR(TrackKind.AUDIO, "sipr"),

    /**
     * Sony ATRAC3, the audio of the PlayStation Portable, of OpenMG and of RealAudio 8: frames of 1024 samples per
     * channel, each of the stream's block size.
     *
     * <p>Two carriages share the constant, told apart by the configuration. As RealAudio carries it, the Matroska
     * {@code A_REAL/ATRC} codec, the packets and the configuration are as for {@link #RA_144}. As WAVE ({@code .at3}),
     * AVI and Matroska {@code A_MS/ACM} files carry it, format tag {@code 0x0270}, a packet is one frame of the block
     * alignment and the configuration is the whole {@code WAVEFORMATEX} structure, its 18 bytes and the
     * {@code cbSize} extra bytes that follow (14 in Sony's files).
     *
     * <p>The containers read and write the stream, but no Smalt artifact decodes it.
     */
    ATRAC3(TrackKind.AUDIO, "atrac3"),

    /**
     * Sony ATRAC3plus, the audio of the PlayStation Portable and PlayStation 3 ({@code .at3} files): a WAVE
     * {@code WAVEFORMATEXTENSIBLE} sub-format, GUID {@code E923AABF-CB58-4471-A119-FFFA01E4CE62}.
     *
     * <p>A packet is one frame of 2048 samples per channel, of the format's block alignment. The configuration is the
     * whole {@code WAVEFORMATEXTENSIBLE} structure, its 40 bytes and the extra bytes that follow (12 in Sony's files).
     *
     * <p>The containers read and write the stream, but no Smalt artifact decodes it.
     */
    ATRAC3PLUS(TrackKind.AUDIO, "atrac3p"),

    /**
     * RealAudio Lossless, the Matroska {@code A_REAL/RALF} codec, with packets and configuration as for
     * {@link #RA_144}.
     */
    RALF(TrackKind.AUDIO, "ralf"),

    // TODO: QDesign Music Codec 1 and 2 decoding: QDesign published no specification of either bitstream, and the
    // only decoders whose behaviour is known are QuickTime's (closed) and FFmpeg's (LGPL), so no decoder can be written
    // from a permitted source.
    /**
     * QDesign Music Codec 2 (QDM2), the music codec of QuickTime 4 to 6: the QuickTime sample description
     * {@code QDM2}.
     *
     * <p>A packet is one superblock of the stream's packet size. The configuration is the body of the sample
     * description's {@code wave} atom, its child atoms with their headers: {@code frma} naming {@code QDM2}, the
     * {@code QDCA} atom (channels, sampling rate, bit rate, block and frame sizes) and the {@code QDCP} atom when
     * present.
     *
     * <p>The containers read the stream, but no Smalt artifact decodes it.
     */
    QDM2(TrackKind.AUDIO, "qdm2"),

    /**
     * QDesign Music Codec 1 (QDMC), the music codec of QuickTime 3: the QuickTime sample description {@code QDMC},
     * with packets and configuration as for {@link #QDM2} (its {@code frma} atom naming {@code QDMC}).
     *
     * <p>The containers read the stream, but no Smalt artifact decodes it.
     */
    QDMC(TrackKind.AUDIO, "qdmc"),

    /**
     * An audio codec the demuxer could not identify.
     */
    UNKNOWN_AUDIO(TrackKind.AUDIO, "unknown audio"),

    /**
     * SubRip text subtitles: the Matroska {@code S_TEXT/UTF8} codec and the cues of an SRT file.
     *
     * <p>A packet holds the text of one cue in UTF-8, without the cue number and timing lines, its
     * SubRip markup ({@code <i>}, {@code <b>}, {@code <u>}, {@code <font>}, {@code {\an8}}) kept as
     * text and its lines separated by line feeds; the packet's presentation timestamp and duration
     * are the cue's start and length. Packets may overlap. The track has no configuration.
     */
    SUBRIP(TrackKind.DATA, "subrip"),

    /**
     * WebVTT text subtitles: the cues of a WebVTT file, the Matroska {@code S_TEXT/WEBVTT} and
     * {@code D_WEBVTT} codecs, and the ISO/IEC 14496-30 {@code wvtt} MP4 sample entry.
     *
     * <p>A packet holds the payload of one cue in UTF-8, its WebVTT markup and character
     * references kept as text and its lines separated by line feeds; the cue identifier and the
     * cue settings travel in the packet's {@link PacketSideData#extra()} under
     * {@code "webvtt:identifier"} and {@code "webvtt:settings"} when present. The packet's
     * presentation timestamp and duration are the cue's start and length, and packets may
     * overlap. The configuration is the WebVTT header in UTF-8: the {@code WEBVTT} line and the
     * blocks that precede the first cue ({@code STYLE}, {@code REGION}, {@code NOTE}).
     */
    WEBVTT(TrackKind.DATA, "webvtt"),

    /**
     * 3GPP timed text (3GPP TS 26.245), the {@code tx3g} subtitles of MP4 and MOV files, and the QuickTime
     * {@code text} media the MP4 demuxer converts to it.
     *
     * <p>A packet is one text sample: a 16-bit big-endian text length, the text in UTF-8, then
     * the text modifier boxes ({@code styl}, {@code hlit}, {@code tbox} and the others); a
     * sample with no text clears the screen. Samples follow each other without gaps or overlaps.
     * The configuration is the body of the {@code tx3g} sample entry after its eight leading
     * bytes: the display flags, justification, background color, default text box, default
     * style and the {@code ftab} font table.
     */
    MOV_TEXT(TrackKind.DATA, "mov_text"),

    /**
     * Advanced SubStation Alpha (and SubStation Alpha) subtitles, the Matroska {@code S_TEXT/ASS}
     * and {@code S_TEXT/SSA} codecs and the events of {@code .ass} and {@code .ssa} files.
     *
     * <p>A packet holds one event in UTF-8 in the Matroska block form: the fields
     * {@code ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text} separated by
     * commas, its override tags kept as text, the layer 0 for an SSA event. The configuration is the script
     * header in UTF-8: every line of the script but its {@code Dialogue} lines, so the {@code [Script Info]} and
     * styles sections, the {@code [Events]} format line and any other section; its {@code ScriptType} and styles
     * section tell an SSA (v4.00) script from an ASS (v4.00+) one.
     */
    ASS(TrackKind.DATA, "ass"),

    /**
     * Timed Text Markup Language (W3C TTML, including its IMSC profiles), the ISO/IEC 14496-30
     * {@code stpp} subtitles of MP4 files.
     *
     * <p>A packet is one TTML document in XML, as an MP4 sample stores it, covering the packet's
     * presentation timestamp and duration; its time expressions count from the start of the
     * track, not of the packet. Packets follow each other without overlapping. A document of the IMSC image
     * profile is followed in its packet by the PNG images it references as {@code urn:mpeg:14496-30:subs:N}
     * ({@code N} counting the images from 1), as an MP4 sample stores them; the MP4 muxers delimit them with a
     * {@code subs} box. The configuration
     * is the body of the {@code stpp} sample entry after its eight leading bytes: the
     * {@code namespace}, {@code schema_location} and {@code auxiliary_mime_types} fields as
     * null-terminated UTF-8 strings (the first a space-separated list of the XML namespaces the
     * documents use, the others possibly empty), then any child boxes of the entry, such as
     * {@code btrt}. A track without a configuration uses the TTML namespace alone:
     * {@snippet :
     * http://www.w3.org/ns/ttml\0\0\0
     * }
     * The packets are documents rather than cues, so this is not one of the text formats of
     * {@link #isSubtitle()}; the {@code subtitle} package decodes their cues.
     */
    TTML(TrackKind.DATA, "ttml"),

    /**
     * Blu-ray Presentation Graphic Stream bitmap subtitles (HDMV PGS): {@code .sup} files, the Matroska
     * {@code S_HDMV/PGS} codec and {@code stream_type 0x90} of MPEG transport streams.
     *
     * <p>A packet holds one or more segments, each a segment type byte, a 16-bit big-endian length and the segment
     * body: the segments of a {@code .sup} file without their {@code "PG"} marker and timestamps. A display set (a
     * presentation composition segment, then the window, palette and object definition segments it uses, then an
     * end segment) comes in one packet or spread over consecutive packets; the presentation timestamp of the packet
     * holding the presentation composition segment is the time the display set is shown. The track has no
     * configuration. {@link com.github.auties00.smalt.subtitle.BitmapSubtitleDecoder} decodes the pictures.
     */
    PGS(TrackKind.DATA, "hdmv_pgs_subtitle"),

    /**
     * DVB bitmap subtitles (ETSI EN 300 743): {@code stream_type 0x06} with a subtitling descriptor in MPEG transport
     * streams and the Matroska {@code S_DVBSUB} codec.
     *
     * <p>A packet holds the subtitling segments of one PES packet, each starting with the sync byte {@code 0x0F},
     * without the {@code data_identifier}, {@code subtitle_stream_id} and {@code end_of_PES_data_field_marker} of
     * the PES data field. Its presentation timestamp is the time the display set it holds is shown. The
     * configuration, when the track has one, is the body of the subtitling descriptor, eight bytes per subtitle
     * service:
     * {@snippet :
     * ISO_639_language_code (3 bytes), subtitling_type (1), composition_page_id (2), ancillary_page_id (2)
     * }
     * The first service is the one decoded; a track without a configuration decodes the first page it meets.
     */
    DVB_SUBTITLE(TrackKind.DATA, "dvb_subtitle"),

    /**
     * DVD subpicture bitmap subtitles (VobSub): the {@code .idx} and {@code .sub} file pair, the Matroska
     * {@code S_VOBSUB} codec and the MP4 {@code mp4s} sample entry with object type {@code 0xE0}.
     *
     * <p>A packet is one subpicture unit: its 16-bit big-endian size, the run-length coded pixels and the display
     * control sequences, whose delays count from the packet's presentation timestamp. The configuration, when the
     * track has one, is the VobSub index header in UTF-8, as Matroska stores it: the lines of an {@code .idx} file
     * before its first stream, among them {@code size: 720x480} and the 16 colors of
     * {@code palette: 000000, ...}. A track without a configuration shows its pictures in a 720 by 576 frame (480
     * for a 29.97 Hz source) with a gray palette.
     */
    DVD_SUBTITLE(TrackKind.DATA, "dvd_subtitle"),

    /**
     * DVB teletext (ETSI EN 300 706, carried in MPEG transport streams as ETSI EN 300 472 describes):
     * {@code stream_type 0x06} with a teletext descriptor.
     *
     * <p>A packet is the PES data field of one PES packet: the {@code data_identifier} byte, then the data units,
     * each a {@code data_unit_id}, a {@code data_unit_length} and, for teletext data units, the 44 bytes of one
     * teletext packet as transmitted (least significant bit first). The configuration, when the track has one, is
     * the body of the teletext descriptor, five bytes per page:
     * {@snippet :
     * ISO_639_language_code (3 bytes), teletext_type (5 bits) and magazine_number (3 bits), page_number (BCD byte)
     * }
     * {@link com.github.auties00.smalt.subtitle.SubtitleDecoder} decodes the text of one page.
     */
    DVB_TELETEXT(TrackKind.DATA, "dvb_teletext"),

    /**
     * Blu-ray HDMV text subtitles (TextST): the Matroska {@code S_HDMV/TEXTST} codec.
     *
     * <p>A packet is one dialog presentation segment of the Blu-ray specification (part 3, section 9.15.4.3), its
     * text in UTF-8; the packet's timestamp and duration, not the segment's start and end times, say when and how
     * long it shows. The configuration, when the track has one, is the stream's dialog style segment.
     */
    HDMV_TEXT_SUBTITLE(TrackKind.DATA, "hdmv_text_subtitle"),

    /**
     * Kate (Karaoke And Text Encapsulation) subtitles: the Ogg Kate streams of the Xiph Kate format and the
     * Matroska {@code S_KATE} codec.
     *
     * <p>A packet is one Kate data packet (a text, keepalive or end packet), its timestamp the start of its event
     * and the duration of a text packet its event's. The configuration is the Kate header packets (the
     * identification header, the comment header and the others its {@code num_headers} counts) Xiph-laced, as the
     * Matroska {@code CodecPrivate} stores them.
     */
    KATE(TrackKind.DATA, "kate"),

    /**
     * Universal Subtitle Format subtitles: the Matroska {@code S_TEXT/USF} codec.
     *
     * <p>A packet is the XML content of one {@code subtitle} element, without the element itself, its timestamp and
     * duration the element's start and length. The configuration, when the track has one, is the
     * {@code USFSubtitles} element holding the {@code metadata}, {@code styles} and {@code effects} of the stream.
     */
    USF(TrackKind.DATA, "usf"),

    /**
     * Bitmap subtitles stored as BMP pictures: the Matroska {@code S_IMAGE/BMP} codec.
     *
     * <p>A packet is one picture as a complete BMP file, its timestamp and duration when and how long it shows. The
     * track has no configuration.
     */
    BMP_SUBTITLE(TrackKind.DATA, "bmp_subtitle"),

    /**
     * DivX XSUB bitmap subtitles: the {@code DXSB} and {@code DXSA} streams of AVI and DivX files.
     *
     * <p>A packet is one subtitle as an AVI chunk stores it: its display time as 27 characters
     * {@code [HH:MM:SS.mmm-HH:MM:SS.mmm]}, then, little-endian, the width, height, left and top column and line, right
     * column and bottom line of the picture and the size of the coded lines of its first field (16 bits each), its
     * four colors as red, green and blue bytes, for {@code DXSA} their four alpha bytes, and the coded lines: the even
     * lines of the picture, then the odd ones, each as runs of a 2-bit color index whose length is coded on 2, 6, 10
     * or 14 bits after as many leading zero bits as the length needs (a length of zero filling the rest of the line),
     * a line ending on a byte boundary. Color index 0 of a {@code DXSB} stream is transparent and the others opaque.
     * The packet's presentation timestamp and duration are the times its display time gives. The configuration, when
     * the track has one, is the stream's FourCC in ASCII, {@code DXSB} or {@code DXSA}, without which the packets are
     * read as {@code DXSB}; the track's size is that of the video the pictures are placed on.
     * {@link com.github.auties00.smalt.subtitle.BitmapSubtitleDecoder} decodes the pictures.
     */
    XSUB(TrackKind.DATA, "xsub"),

    /**
     * SCTE 27 bitmap subtitles (ANSI/SCTE 27, "Subtitling Methods for Broadcast Cable"): the subtitle messages of
     * {@code stream_type 0x82} in MPEG transport streams.
     *
     * <p>A packet is the {@code message_body()} of one {@code subtitle_message()} (ANSI/SCTE 27 table 5.2), the
     * segments of a segmented message joined: from its {@code ISO_639_language_code} to the end of its descriptors,
     * without the section header, the segmentation overlay and the {@code CRC_32}. It starts with the display mode
     * flags, the display standard, the in-cue time and the display duration, then the {@code simple_bitmap()}: a
     * monochrome run-length coded bitmap with its position, its character color, an optional frame and an optional
     * outline or drop shadow. The packet's presentation timestamp is the in-cue time ({@code display_in_PTS}, or the
     * time the message arrives for one marked {@code immediate}) and its duration the display duration. The track has
     * no configuration. {@link com.github.auties00.smalt.subtitle.BitmapSubtitleDecoder} decodes the pictures.
     */
    SCTE27_SUBTITLE(TrackKind.DATA, "scte_27"),

    /**
     * CEA-608 (line 21) closed captions, the {@code c608} closed caption tracks of QuickTime files.
     *
     * <p>A packet holds the caption data of one video frame as ATSC A/53 {@code cc_data} constructs, three bytes
     * each:
     * {@snippet :
     * marker_bits (5 bits, 11111), cc_valid (1 bit), cc_type (2 bits), cc_data_1 (8 bits), cc_data_2 (8 bits)
     * }
     * with {@code cc_type} 0 for the byte pairs of field 1 (channels CC1, CC2 and text channels T1, T2) and 1 for
     * those of field 2 (CC3, CC4, T3, T4), the data bytes with their odd parity bits. The track has no
     * configuration. {@link com.github.auties00.smalt.subtitle.SubtitleDecoder} decodes the text of one channel,
     * {@link com.github.auties00.smalt.subtitle.CaptionEncoder} encodes cues into packets.
     */
    CEA_608(TrackKind.DATA, "eia_608"),

    /**
     * CEA-708 digital television closed captions, the {@code c708} closed caption tracks of QuickTime files, and
     * the closed captions carried inside H.264, HEVC and MPEG-2 video
     * ({@link com.github.auties00.smalt.subtitle.ClosedCaptions}).
     *
     * <p>A packet holds the caption data of one video frame as the {@code cc_data} constructs of {@link #CEA_608},
     * of every {@code cc_type}: 2 and 3 for the bytes of the DTVCC caption channel packets (3 starting a packet)
     * and 0 and 1 for the CEA-608 compatibility byte pairs. The track has no configuration.
     * {@link com.github.auties00.smalt.subtitle.SubtitleDecoder} decodes the text of one caption service or of one
     * CEA-608 channel, {@link com.github.auties00.smalt.subtitle.CaptionEncoder} encodes cues into packets.
     */
    CEA_708(TrackKind.DATA, "cea_708"),

    /**
     * A data, subtitle, or metadata stream.
     */
    DATA(TrackKind.DATA, "data");

    /**
     * The kind of stream this codec codes.
     */
    private final TrackKind kind;

    /**
     * The short lowercase name used in diagnostics.
     */
    private final String displayName;

    /**
     * Constructs a constant.
     *
     * @param kind        the kind of stream
     * @param displayName the short diagnostic name
     */
    Codec(TrackKind kind, String displayName) {
        this.kind = kind;
        this.displayName = displayName;
    }

    /**
     * Returns the kind of stream this codec codes.
     *
     * @return the stream kind
     */
    public TrackKind kind() {
        return kind;
    }

    /**
     * Returns the short lowercase name used in diagnostics.
     *
     * @return the display name, for example {@code "h264"}
     */
    public String displayName() {
        return displayName;
    }

    /**
     * Returns whether this constant is one of the uncompressed PCM formats.
     *
     * @return {@code true} for the {@code PCM_*} constants
     */
    public boolean isPcm() {
        return name().startsWith("PCM_");
    }

    /**
     * Returns whether this codec is uncompressed 1-bit DSD audio.
     *
     * @return {@code true} for {@link #DSD_LSBF}, {@link #DSD_MSBF}, {@link #DSD_LSBF_PLANAR} and
     * {@link #DSD_MSBF_PLANAR}
     */
    public boolean isDsd() {
        return this == DSD_LSBF || this == DSD_MSBF || this == DSD_LSBF_PLANAR || this == DSD_MSBF_PLANAR;
    }

    /**
     * Returns the size of one coded sample of one channel of a PCM format.
     *
     * <p>A-law and mu-law samples are 8 bits wide; 24-bit samples are packed in three bytes.
     *
     * @return the bits per sample, 8, 16, 24, 32 or 64, or empty when this constant is not a
     *         {@linkplain #isPcm() PCM format}
     */
    public OptionalInt pcmBitsPerSample() {
        return switch (this) {
            case PCM_U8, PCM_S8, PCM_ALAW, PCM_MULAW -> OptionalInt.of(8);
            case PCM_S16LE, PCM_S16BE -> OptionalInt.of(16);
            case PCM_S24LE, PCM_S24BE -> OptionalInt.of(24);
            case PCM_S32LE, PCM_S32BE, PCM_F32LE, PCM_F32BE -> OptionalInt.of(32);
            case PCM_S64LE, PCM_S64BE, PCM_F64LE, PCM_F64BE -> OptionalInt.of(64);
            default -> OptionalInt.empty();
        };
    }

    /**
     * Returns whether this constant is one of the text subtitle formats.
     *
     * @return {@code true} for {@link #SUBRIP}, {@link #WEBVTT}, {@link #MOV_TEXT} and {@link #ASS}
     */
    public boolean isSubtitle() {
        return this == SUBRIP || this == WEBVTT || this == MOV_TEXT || this == ASS;
    }

    /**
     * Returns whether this constant is one of the bitmap subtitle formats, whose cues are pictures.
     *
     * @return {@code true} for {@link #PGS}, {@link #DVB_SUBTITLE}, {@link #DVD_SUBTITLE}, {@link #XSUB} and
     * {@link #SCTE27_SUBTITLE}
     */
    public boolean isBitmapSubtitle() {
        return this == PGS || this == DVB_SUBTITLE || this == DVD_SUBTITLE || this == XSUB
                || this == SCTE27_SUBTITLE;
    }

    /**
     * Returns whether this constant is one of the caption formats: streams of text that a stateful decoder
     * builds into cues, a page or a screen at a time.
     *
     * @return {@code true} for {@link #DVB_TELETEXT}, {@link #CEA_608} and {@link #CEA_708}
     */
    public boolean isCaption() {
        return this == DVB_TELETEXT || this == CEA_608 || this == CEA_708;
    }
}
