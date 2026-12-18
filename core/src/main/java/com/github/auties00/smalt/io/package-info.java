/**
 * Byte sources and sinks: {@link MediaSource} is the random-access input every decoder, demuxer and prober
 * reads, and {@link MediaSink} the output every encoder and muxer writes. {@link MemoryMediaSource} is the
 * source of bytes already in memory: its reads neither fail nor wait, so the decoders' overloads that take one
 * and the {@code byte[]} methods of the registries and of the other entry points that read their whole input
 * within the call never declare {@link java.io.IOException}; they declare {@link InterruptedException}, since an
 * interrupt of their thread stops the decoding or the other work they do. A presentation of
 * many files (an HLS playlist, a DASH manifest) and an image stored in another file are refused in memory with
 * {@link com.github.auties00.smalt.exception.MediaException.Unsupported}; readers that keep reading their input
 * after they open (demuxers, audio, video, animation and page readers) take a {@link MediaSource} only.
 *
 * <p>A {@link MediaSink} write that ends with {@link InterruptedException} took nothing, and the sink stays at its
 * position, so the call or another one can follow; the sinks of {@link MediaSink} state how each keeps that rule (a
 * file sink reopens its file and completes the write, a stream sink keeps the rest of a write it began and writes it
 * first at the next call, a {@link ByteArrayMediaSink} never waits). On that rule every writer that writes to a sink
 * (the muxers, the audio, video, animation and page writers, the TIFF encoder, the package writer, the remuxer, the
 * tag editor and the transcoder) makes its calls atomic: a write, {@code addTrack} or {@code finish} that ends with
 * {@link InterruptedException} had no effect, the same call or a different one may follow, and the finished output
 * is that of a run without the interrupt. Only an {@link java.io.IOException} leaves a writer usable for nothing but
 * {@code close()}.
 *
 * <p>Unless otherwise noted, passing a {@code null} argument to a constructor or method in any class or
 * interface in this package will cause a {@link NullPointerException} to be thrown. The {@code @param}
 * definition summarizes the null behavior; {@code @throws NullPointerException} is not documented on each
 * method. Methods that take an object and return a boolean return {@code false} for {@code null}.
 */
package com.github.auties00.smalt.io;
