/**
 * Reading HTTP Live Streaming presentations ({@link HlsDemuxer}): master and media playlists (RFC 8216 and
 * draft-pantos-hls-rfc8216bis) and the segments they name, the variant and renditions to read and how a live
 * playlist is followed set by {@link HlsDemuxerOptions}, and the variants ({@link HlsVariant}) and date ranges
 * ({@link HlsDateRange}) of a presentation.
 *
 * <p>Unless otherwise noted, passing a {@code null} argument to a constructor or method in any class or
 * interface in this package will cause a {@link NullPointerException} to be thrown. The {@code @param}
 * definition summarizes the null behavior; {@code @throws NullPointerException} is not documented on each
 * method. Methods that take an object and return a boolean return {@code false} for {@code null}.
 */
package com.github.auties00.smalt.container.hls;
