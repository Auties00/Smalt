package com.github.auties00.smalt.video.support;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.spi.ContainerProvider;
import com.github.auties00.smalt.testkit.container.IvfReader;
import java.io.IOException;

/**
 * Lets {@code Containers}, {@code VideoReader} and the prober of the video tests read the IVF files of the VP9 and
 * AV1 conformance vectors (and the IVF files reference encoders write) through the test kit's {@link IvfReader}.
 * Smalt supports no IVF file; this provider exists only on the test class path ({@code META-INF/services} of the
 * video tests).
 */
public final class IvfContainerProvider implements ContainerProvider {
    /** Constructs the provider; {@link java.util.ServiceLoader} calls this constructor. */
    public IvfContainerProvider() {
    }

    @Override
    public String name() {
        return "ivf";
    }

    @Override
    public boolean matches(byte[] header, long offset) {
        return offset == 0 && header.length >= 32 && header[0] == 'D' && header[1] == 'K' && header[2] == 'I'
                && header[3] == 'F';
    }

    @Override
    public boolean demuxes() {
        return true;
    }

    @Override
    public Demuxer openDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException.Malformed,
            InterruptedException {
        return new IvfReader(source, options);
    }
}
