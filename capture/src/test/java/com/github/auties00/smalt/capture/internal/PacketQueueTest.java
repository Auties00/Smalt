package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.capture.CameraPixelFormat;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the queue of passed-through camera frames: order, ownership, key-frame resynchronization after an
 * overflow, and the end-of-stream semantics of the picture exchange.
 */
@DisplayName("compressed frame queue")
class PacketQueueTest {
    private static final byte[] IDR = {0, 0, 0, 1, 0x65, 1};
    private static final byte[] SLICE = {0, 0, 0, 1, 0x41, 2};

    private static PacketQueue queue(int capacity) {
        var clock = new AtomicLong(5_000);
        return new PacketQueue(CameraPixelFormat.H264, capacity, clock::get, 1_000);
    }

    @Test
    @DisplayName("delivers frames in order as owned packets with key flags and microsecond times")
    void order() throws CaptureException, InterruptedException {
        var queue = queue(8);
        assertEquals(4, queue.micros());
        var buffer = IDR.clone();
        assertTrue(queue.offer(buffer, buffer.length, 10));
        buffer[5] = 99;
        assertTrue(queue.offer(SLICE, SLICE.length - 1, 20));
        var first = queue.take();
        assertArrayEquals(IDR, first.data());
        assertTrue(first.keyframe());
        assertEquals(10, first.pts());
        assertEquals(10, first.dts());
        assertEquals(0, first.trackId());
        assertEquals(Packet.UNKNOWN_DURATION, first.duration());
        var second = queue.take();
        assertEquals(SLICE.length - 1, second.size());
        assertFalse(second.keyframe());
        assertEquals(20, second.pts());
    }

    @Test
    @DisplayName("an overflow drops the queued frames and every frame up to the next key frame")
    void overflow() throws CaptureException, InterruptedException {
        var queue = queue(3);
        queue.offer(IDR, IDR.length, 0);
        queue.offer(SLICE, SLICE.length, 1);
        queue.offer(SLICE, SLICE.length, 2);
        assertFalse(queue.offer(SLICE, SLICE.length, 3));
        assertFalse(queue.offer(SLICE, SLICE.length, 4));
        assertTrue(queue.offer(IDR, IDR.length, 5));
        assertTrue(queue.offer(SLICE, SLICE.length, 6));
        assertEquals(5, queue.dropped());
        var times = new ArrayList<Long>();
        queue.finish();
        for (var packet = queue.take(); packet != null; packet = queue.take()) {
            times.add(packet.pts());
        }
        assertEquals(List.of(5L, 6L), times);
        assertFalse(queue.offer(IDR, IDR.length, 7));
    }

    @Test
    @DisplayName("a failure is thrown once after the queued frames; close ends a blocked take")
    void ends() throws Exception {
        var queue = queue(4);
        queue.offer(IDR, IDR.length, 0);
        var failure = new CaptureException.DeviceUnavailable("gone");
        queue.fail(failure);
        assertTrue(queue.isStopped());
        assertTrue(queue.take().keyframe());
        assertSame(failure, assertThrows(CaptureException.DeviceUnavailable.class, queue::take));
        assertNull(queue.take());

        var blocked = queue(4);
        var result = new AtomicReference<Object>("pending");
        var reader = Thread.ofPlatform().start(() -> {
            try {
                result.set(blocked.take());
            } catch (InterruptedException exception) {
                result.set(exception);
            } catch (CaptureException exception) {
                throw new AssertionError(exception);
            }
        });
        Thread.sleep(50);
        blocked.close();
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> reader.join());
        assertNull(result.get());
        assertFalse(blocked.offer(IDR, IDR.length, 1));
    }

    @Test
    @DisplayName("accepts only compressed formats and a positive capacity")
    void arguments() {
        assertThrows(IllegalArgumentException.class, () -> new PacketQueue(CameraPixelFormat.YUV420));
        assertThrows(IllegalArgumentException.class, () -> new PacketQueue(CameraPixelFormat.MJPEG, 0, System::nanoTime, 0));
        assertEquals(CameraPixelFormat.MJPEG, new PacketQueue(CameraPixelFormat.MJPEG).format());
    }
}
