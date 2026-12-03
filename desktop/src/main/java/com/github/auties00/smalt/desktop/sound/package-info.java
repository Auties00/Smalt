/**
 * Java Sound file reader, format conversion and file writer providers backed by the Smalt codec registries, a
 * mixer provider of the capture devices of {@code smalt-capture}, and {@link SampledAudio}, which converts between
 * Smalt samples and Java Sound streams.
 *
 * <p>Unless otherwise noted, passing a {@code null} argument to a constructor or method in any class or
 * interface in this package will cause a {@link NullPointerException} to be thrown. The {@code @param}
 * definition summarizes the null behavior; {@code @throws NullPointerException} is not documented on each
 * method. Methods that take an object and return a boolean return {@code false} for {@code null}.
 */
package com.github.auties00.smalt.desktop.sound;
