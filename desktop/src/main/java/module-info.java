/**
 * Desktop integration of Smalt: ImageIO readers and writers and Java Sound providers backed by the
 * Smalt codec registries.
 *
 * <p>With this module present, {@code javax.imageio.ImageIO} reads every image format the Smalt
 * codec artifacts present at run time decode and the JDK does not (WebP still and animated, APNG,
 * ICO and CUR, JPEG XL, and AVIF or HEIC once an artifact decodes them), reads TIFF under the format name
 * {@code smalt-tiff} with every page as an image index, BMP under the format name {@code smalt-bmp} with every
 * bitmap of an OS/2 bitmap array as an image index, and the lossless, arithmetic and 12-bit files the JDK's JPEG
 * reader cannot decode under the format name {@code smalt-jpeg}, and writes WebP, ICO, JPEG XL, AVIF, HEIC, APNG
 * (format name {@code apng}) and, under the format names {@code smalt-gif}, {@code smalt-tiff} and
 * {@code smalt-bmp}, GIF with Smalt's quantizing encoder, TIFF with Smalt's LZW encoder and BMP with Smalt's
 * encoder, with their metadata, stream metadata, EXIF thumbnails, 16-bit images, rasters and (TIFF pages, icon
 * entries, animations) sequences, and
 * {@code javax.sound.sampled.AudioSystem} reads Ogg (Opus, Vorbis, FLAC), FLAC, MP3, AAC, M4A,
 * Matroska, AMR, CAF and the audio of video files, and the WAVE and AIFF-C variants the JDK's readers decline,
 * decodes it to PCM, encodes PCM to the compressed codecs, writes Ogg Opus and Vorbis, FLAC, MP3, M4A and ADTS
 * AAC, AMR, CAF (ALAC or PCM), RF64, AIFF-C, Matroska and WebM files, and, with {@code smalt-capture} present,
 * records its microphones and the loopbacks of its speakers through Java Sound mixers. The module names no codec:
 * add the codec artifacts ({@code smalt-image}, {@code smalt-audio}, {@code smalt-mpeg}, {@code smalt-video}) for
 * the formats you want, and {@code smalt-capture} for the capture devices.
 * {@code BufferedImages} and {@code SampledAudio} convert between Smalt's pictures and samples and their
 * AWT and Java Sound counterparts.
 *
 * @provides javax.imageio.spi.ImageReaderSpi the readers of the formats the codec artifacts decode
 * and the JDK does not, of TIFF as {@code smalt-tiff}, of BMP as {@code smalt-bmp} and of JPEG as
 * {@code smalt-jpeg}
 * @provides javax.imageio.spi.ImageWriterSpi WebP, JPEG XL, AVIF, HEIC, APNG, GIF ({@code smalt-gif}), ICO,
 * TIFF ({@code smalt-tiff}) and BMP ({@code smalt-bmp})
 * @provides javax.sound.sampled.spi.AudioFileReader the audio files and the audio of the video files the
 * codec artifacts decode, and the WAVE and AIFF-C variants the JDK's readers decline
 * @provides javax.sound.sampled.spi.FormatConversionProvider decoding of those streams to PCM, and
 * encoding of PCM to Opus, Vorbis, FLAC, MP3, AAC and AMR
 * @provides javax.sound.sampled.spi.AudioFileWriter Ogg Opus and Vorbis, FLAC, MP3, M4A and ADTS AAC, AMR,
 * CAF, RF64, AIFF-C, Matroska and WebM
 * @provides javax.sound.sampled.spi.MixerProvider mixers of the input devices and of the loopbacks of the output
 * devices of {@code smalt-capture}, when it is present
 */
module com.github.auties00.smalt.desktop {
    // Smalt core: the model and the codec registries
    requires transitive com.github.auties00.smalt;

    // ImageIO and Java Sound
    requires transitive java.desktop;

    // The capture devices behind the Java Sound mixers: optional, used only when the application adds it
    requires static com.github.auties00.smalt.capture;

    // Providers and converters
    exports com.github.auties00.smalt.desktop.imageio;
    exports com.github.auties00.smalt.desktop.sound;

    // The ImageIO plug-ins
    provides javax.imageio.spi.ImageReaderSpi with
            com.github.auties00.smalt.desktop.imageio.SmaltImageReaderSpi,
            com.github.auties00.smalt.desktop.imageio.TiffImageReaderSpi,
            com.github.auties00.smalt.desktop.imageio.BmpImageReaderSpi,
            com.github.auties00.smalt.desktop.imageio.JpegImageReaderSpi;
    provides javax.imageio.spi.ImageWriterSpi with
            com.github.auties00.smalt.desktop.imageio.WebpImageWriterSpi,
            com.github.auties00.smalt.desktop.imageio.JxlImageWriterSpi,
            com.github.auties00.smalt.desktop.imageio.AvifImageWriterSpi,
            com.github.auties00.smalt.desktop.imageio.HeicImageWriterSpi,
            com.github.auties00.smalt.desktop.imageio.ApngImageWriterSpi,
            com.github.auties00.smalt.desktop.imageio.GifImageWriterSpi,
            com.github.auties00.smalt.desktop.imageio.IcoImageWriterSpi,
            com.github.auties00.smalt.desktop.imageio.TiffImageWriterSpi,
            com.github.auties00.smalt.desktop.imageio.BmpImageWriterSpi;

    // The Java Sound providers
    provides javax.sound.sampled.spi.AudioFileReader with
            com.github.auties00.smalt.desktop.sound.SmaltAudioFileReader;
    provides javax.sound.sampled.spi.FormatConversionProvider with
            com.github.auties00.smalt.desktop.sound.SmaltFormatConversionProvider;
    provides javax.sound.sampled.spi.AudioFileWriter with
            com.github.auties00.smalt.desktop.sound.SmaltAudioFileWriter;
    provides javax.sound.sampled.spi.MixerProvider with
            com.github.auties00.smalt.desktop.sound.SmaltMixerProvider;
}
