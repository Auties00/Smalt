package com.github.auties00.smalt.spi;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagWriteOptions;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * A provider of a format core names and implements: it edits the tags of WebVTT files, which core recognizes, reads
 * and writes but does not tag, and implements nothing else. Each tag is a {@code NOTE XSMALTTAG=} comment block right
 * after the signature line, holding the hexadecimal UTF-8 bytes of {@code key=value}; the WebVTT demuxer skips comment
 * blocks.
 */
public final class WebVttTagProvider implements ContainerProvider {
    /** The start of a tag comment block. */
    static final String PREFIX = "NOTE XSMALTTAG=";

    /** The longest file read. */
    private static final int MAX_FILE = 1 << 20;

    public WebVttTagProvider() {
    }

    @Override
    public String name() {
        return "webvtt";
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.WEBVTT;
    }

    @Override
    public boolean editsTags() {
        return true;
    }

    @Override
    public MediaTags readTags(MediaSource source, MediaLimits limits) throws IOException, MediaException.Malformed,
            InterruptedException {
        var tags = MediaTags.builder();
        for (var line : text(source).split("\n")) {
            if (line.startsWith(PREFIX)) {
                var entry = new String(HexFormat.of().parseHex(line, PREFIX.length(), line.length()),
                        StandardCharsets.UTF_8);
                var separator = entry.indexOf('=');
                if (separator <= 0) {
                    throw new MediaException.Malformed("a WebVTT tag comment without a key");
                }
                tags.add(entry.substring(0, separator), entry.substring(separator + 1));
            }
        }
        return tags.build();
    }

    @Override
    public TagRewrite planTags(MediaSource source, MediaTags tags, TagWriteOptions options) throws IOException,
            MediaException.Malformed, InterruptedException {
        var text = text(source);
        var signatureEnd = text.indexOf('\n');
        if (signatureEnd < 0) {
            throw new MediaException.Malformed("the WebVTT signature line does not end");
        }
        var out = new StringBuilder(text.substring(0, signatureEnd + 1));
        for (var entry : tags.entries()) {
            var bytes = (entry.key() + "=" + entry.value()).getBytes(StandardCharsets.UTF_8);
            out.append('\n').append(PREFIX).append(HexFormat.of().formatHex(bytes)).append('\n');
        }
        var rest = text.substring(signatureEnd + 1);
        while (rest.startsWith("\n" + PREFIX)) {
            var end = rest.indexOf('\n', 1);
            rest = end < 0 ? "" : rest.substring(end + 1);
        }
        out.append(rest);
        return TagRewrite.builder().bytes(out.toString().getBytes(StandardCharsets.UTF_8)).build();
    }

    /** {@return the whole file as UTF-8 text} */
    private static String text(MediaSource source) throws IOException, InterruptedException {
        var bytes = new byte[(int) Math.min(source.size(), MAX_FILE)];
        source.readFully(0, bytes, 0, bytes.length);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
