package com.github.auties00.smalt.video.support;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.spi.ContainerProvider;
import java.io.IOException;

/**
 * Lets {@code Containers}, {@code VideoReader} and the prober of the video tests read the YUV4MPEG2 clips of the
 * test data through {@link Y4mReader}. Smalt supports no y4m file; this provider exists only on the test class path
 * ({@code META-INF/services} of the video tests).
 */
public final class Y4mContainerProvider implements ContainerProvider {
    /** The provider's container name. */
    static final String NAME = "y4m";

    /** Constructs the provider; {@link java.util.ServiceLoader} calls this constructor. */
    public Y4mContainerProvider() {
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean matches(byte[] header, long offset) {
        return offset == 0 && Y4mReader.matches(header);
    }

    @Override
    public boolean demuxes() {
        return true;
    }

    @Override
    public Demuxer openDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, InterruptedException {
        return new Y4mReader(source);
    }
}
