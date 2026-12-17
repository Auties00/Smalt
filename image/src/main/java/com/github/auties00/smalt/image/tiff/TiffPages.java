package com.github.auties00.smalt.image.tiff;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChannelPicture;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.PageReader;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.color.ColorTransform;
import com.github.auties00.smalt.image.color.ProfileColorSpace;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.image.tiff.internal.TiffDirectory;
import com.github.auties00.smalt.image.tiff.internal.TiffExif;
import com.github.auties00.smalt.image.tiff.internal.TiffFile;
import com.github.auties00.smalt.image.tiff.internal.TiffPageDecoder;
import com.github.auties00.smalt.image.tiff.internal.TiffTags;
import com.github.auties00.smalt.image.tiff.internal.TransparencyMask;
import com.github.auties00.smalt.internal.check.InterruptGuard;
import com.github.auties00.smalt.internal.region.ImageRegions;
import com.github.auties00.smalt.internal.task.ParallelBands;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Reads the pages of a TIFF file: the image file directories of its main chain, in any order.
 *
 * <p>Opening reads only the directories; each {@link #read(int)} decodes one page with the options
 * the reader was opened with. Sub-directories ({@code SubIFDs}, such as the reduced-resolution
 * levels of a pyramid or the EXIF directory) are not pages; a page's EXIF and GPS directories
 * reach its {@link DecodedImage#exif()}, its {@code XMLPacket} tag its {@link DecodedImage#xmp()},
 * its resolution fields its {@link DecodedImage#density()}, as {@link TiffPage#density()} reads them, and
 * its reduced-resolution levels serve the size hint of {@link ImageDecoderOptions}.
 *
 * <p>The source is not closed by {@link #close()}. Instances are not thread-safe.
 */
public final class TiffPages implements PageReader {
    private final InterruptGuard guard = new InterruptGuard();

    /**
     * The pages, read through the source.
     */
    private final TiffImages<IOException, InterruptedException> images;

    /**
     * Constructs a reader over a parsed file.
     *
     * @param file the parsed file
     * @param options the options applied to every page
     */
    TiffPages(TiffFile<IOException, InterruptedException> file, ImageDecoderOptions options) {
        this.images = new TiffImages<>(file, options);
    }

    @Override
    public int pageCount() {
        return images.pageCount();
    }

    /**
     * Describes a page from its directory without decoding pixels.
     *
     * @param index the page index, from zero to {@link #pageCount()} minus one
     * @return the description
     * @throws IndexOutOfBoundsException if {@code index} is out of range
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the directory has a tag of an invalid type
     * @throws MediaException.LimitExceeded if a tag's values exceed the byte limit, or reading
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public TiffPage page(int index) throws IOException, MediaException, InterruptedException {
        return guard.call(() -> images.page(index));
    }

    /**
     * Reads every entry of a page's directory, whatever its tag.
     *
     * <p>The entries come in the order the directory stores them; when a tag appears twice, both entries
     * are returned. An entry of a field type TIFF does not define is left out. The values of offsets
     * (strip and tile offsets, sub-directory pointers) are returned as stored.
     *
     * @param index the page index, from zero to {@link #pageCount()} minus one
     * @return the entries, unmodifiable
     * @throws IndexOutOfBoundsException if {@code index} is out of range
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the values of an entry lie outside the file
     * @throws MediaException.LimitExceeded if the values of an entry exceed the byte limit
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public List<TiffTag> tags(int index) throws IOException, MediaException, InterruptedException {
        return guard.call(() -> images.tags(index));
    }

    /**
     * {@inheritDoc}
     *
     * <p>{@link ImageInfo#hasAlpha()} follows {@link TiffPage#hasAlpha()}, and is also {@code true}
     * when a transparency mask the decoder supports applies to the page (see {@link #read(int)});
     * {@link ImageInfo#animated()} is always {@code false}: TIFF pages are not frames.
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public ImageInfo probe(int index) throws IOException, MediaException, InterruptedException {
        return guard.call(() -> images.probe(index));
    }

    /**
     * {@inheritDoc}
     *
     * <p>The picture is an {@link RgbaPicture}, or an
     * {@link com.github.auties00.smalt.image.Rgba16Picture} for samples wider than 8 bits when
     * {@link ImageDecoderOptions#highBitDepth()} is set; {@link TiffDecoder} describes the sample
     * conversions. The orientation is reported, not applied.
     *
     * <p>When the options ask for a minimum size and the page has reduced-resolution levels, the
     * smallest level still at least {@link ImageDecoderOptions#minWidth()} wide and
     * {@link ImageDecoderOptions#minHeight()} tall is decoded instead of the page, and
     * {@link DecodedImage#sourceWidth()} and {@link DecodedImage#sourceHeight()} report the page's
     * size. A level is a directory marked reduced-resolution ({@code NewSubfileType} bit 0, and
     * not a transparency mask) that is smaller than the page with the same aspect ratio, to within
     * a pixel: one listed in the page's {@code SubIFDs} (or chained after one), or a main-chain
     * directory that follows the page with only reduced-resolution directories between them. A
     * level that cannot be decoded is passed over for the next larger one, ending at the page
     * itself. The color profile, EXIF block and orientation are always the page's.
     *
     * <p>A CMYK page is converted naively and reports an empty {@link DecodedImage#colorProfile()},
     * since its embedded CMYK profile does not describe those pixels; with
     * {@link ImageDecoderOptions#convertToSrgb()} set and an embedded CMYK profile, a CMYK page
     * without alpha is converted to sRGB through that profile instead. L*a*b*, LogL and LogLuv
     * pages are rendered for display (see {@link TiffDecoder}) and also report an empty color
     * profile. A separated page of another ink set ({@code InkSet} 2) is converted to sRGB through its
     * embedded ICC profile, which must have one channel per ink; the result reports the sRGB profile and
     * no embedded profile. Every other page reports the profile its ICC tag declares and, with
     * {@link ImageDecoderOptions#convertToSrgb()} set, is converted as
     * {@link ImageOps#toSrgb(DecodedImage)} converts it. With {@link ImageDecoderOptions#keepChannels()} set
     * (and {@link ImageDecoderOptions#convertToSrgb()} not set), the pages {@link TiffDecoder} lists decode to
     * channel pictures instead.
     *
     * <p>A transparency mask (photometric interpretation 4) applies to the page it masks: the nearest
     * page before it in the main chain that is neither a mask nor reduced-resolution, or the page whose
     * {@code SubIFDs} list it. The mask covers the whole picture whatever its own size; each pixel's alpha
     * is multiplied by the mean of the mask samples over its area (1-bit samples: 0 outside the masked
     * region, 1 inside), or by the mask sample under its center when the mask is smaller, and a picture
     * without alpha gains it. A mask that cannot be decoded is ignored. A mask page read by itself
     * decodes as a black-is-zero gray picture.
     *
     * <p>With a {@linkplain ImageDecoderOptions#region() region}, only the strips or tiles that the region
     * intersects are read and decoded, of the page or of the level the hint scaled from the region to the page
     * selects, and the limits bound them rather than the page; a transparency mask is decoded over the same
     * rectangle.
     *
     * @param index the page index, from zero to {@link #pageCount()} minus one
     * @return the decoded page
     * @throws IllegalArgumentException     if the region of the options does not lie inside the page
     * @throws IndexOutOfBoundsException    if {@code index} is out of range
     * @throws IOException            if reading the source fails
     * @throws MediaException.Malformed     if the page is corrupt
     * @throws MediaException.Unsupported   if the page uses a feature the decoder lacks, or if a separated
     *                                      page of an ink set other than CMYK has no embedded ICC profile
     *                                      with one channel per ink that converts to sRGB
     * @throws MediaException.LimitExceeded if the page exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    @Override
    public DecodedImage read(int index) throws IOException, MediaException, InterruptedException {
        return guard.call(() -> images.read(index));
    }
}
