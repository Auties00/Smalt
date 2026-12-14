/**
 * Byte sources and sinks: {@link MediaSource} is the random-access input every decoder, demuxer and prober
 * reads, and {@link MediaSink} the output every encoder and muxer writes. {@link MemoryMediaSource} is the
 * source of bytes already in memory: its reads neither fail nor wait, so the decoders' overloads that take one
 * and the {@code byte[]} methods of the registries and of the other entry points that read their whole input
 * within the call declare neither {@link java.io.IOException} nor {@link InterruptedException}. A presentation of
 * many files (an HLS playlist, a DASH manifest) and an image stored in another file are refused in memory with
 * {@link com.github.auties00.smalt.exception.MediaException.Unsupported}; readers that keep reading their input
 * after they open (demuxers, audio, video, animation and page readers) take a {@link MediaSource} only.
 *
 * <p>Unless otherwise noted, passing a {@code null} argument to a constructor or method in any class or
 * interface in this package will cause a {@link NullPointerException} to be thrown. The {@code @param}
 * definition summarizes the null behavior; {@code @throws NullPointerException} is not documented on each
 * method. Methods that take an object and return a boolean return {@code false} for {@code null}.
 */
package com.github.auties00.smalt.io;
