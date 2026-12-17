package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.util.Optional;

/**
 * Interrupts the waits of a reader that opens several files: each request of a file, each read of one, and each wait
 * the test calls {@link #point()} from.
 */
public final class InterruptedFiles implements InterruptedReaders.Interrupter {
    private int left;

    @Override
    public void arm(int point) {
        left = point;
    }

    @Override
    public void disarm() {
        left = 0;
    }

    /**
     * Counts a wait, which ends with the armed interrupt when its turn has come.
     */
    public void point() throws InterruptedException {
        if (left > 0 && --left == 0) {
            throw new InterruptedException("injected interrupt");
        }
    }

    /**
     * Returns a resolver whose requests and files are interrupted.
     *
     * @param files supplies the files
     * @return the resolver
     */
    public DataReferenceResolver of(DataReferenceResolver files) {
        return reference -> {
            point();
            var file = files.resolve(reference);
            return file.isEmpty() ? file : Optional.of(of(file.get()));
        };
    }

    /**
     * Returns a source whose reads are interrupted.
     *
     * @param file the source
     * @return the source, which closes {@code file}
     */
    public MediaSource of(MediaSource file) {
        return new MediaSource() {
            @Override
            public long size() {
                return file.size();
            }

            @Override
            public int read(long position, byte[] buffer, int offset, int length) throws IOException,
                    InterruptedException {
                point();
                return file.read(position, buffer, offset, length);
            }

            @Override
            public void close() {
                file.close();
            }
        };
    }
}
