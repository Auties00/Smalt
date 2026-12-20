package com.github.auties00.smalt.internal.anim;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("SeekableAnimationReader")
class SeekableAnimationReaderTest {
    private static final long DURATION = 100_000;

    /**
     * An animation of {@code frames} frames of {@link #DURATION} each, whose read of frame {@code failAt} fails and
     * whose read number {@code interruptAt} (counted over every reader the script opens) is interrupted.
     */
    private static final class Script {
        private final int frames;
        private final int failAt;
        private int interruptAt = -1;
        private int reads;
        private int opens;
        private int framesAfterReopen = -1;

        Script(int frames, int failAt) {
            this.frames = frames;
            this.failAt = failAt;
        }

        AnimationReader open() {
            opens++;
            var count = opens > 1 && framesAfterReopen >= 0 ? framesAfterReopen : frames;
            return new AnimationReader() {
                private int next;

                @Override
                public int width() {
                    return 1;
                }

                @Override
                public int height() {
                    return 1;
                }

                @Override
                public int loopCount() {
                    return 0;
                }

                @Override
                public int frameCount() {
                    return count;
                }

                @Override
                public AnimationFrame read() throws MediaException, InterruptedException {
                    if (reads++ == interruptAt) {
                        throw new InterruptedException("scripted");
                    }
                    if (next == failAt) {
                        throw new MediaException.Malformed("frame " + next + " is damaged");
                    }
                    if (next == count) {
                        return null;
                    }
                    var picture = RgbaPicture.allocate(1, 1, false);
                    return new AnimationFrame(picture, next++ * DURATION, DURATION);
                }
            };
        }
    }

    private static List<Long> drain(AnimationReader reader) throws Exception {
        var times = new ArrayList<Long>();
        for (var frame = reader.read(); frame != null; frame = reader.read()) {
            times.add(frame.timestampMicros());
        }
        return times;
    }

    @Nested
    @DisplayName("without failures")
    class Plain {
        @Test
        @DisplayName("reads every frame, and a seek returns the frame shown at the target next")
        void seeks() throws Exception {
            var script = new Script(5, -1);
            var reader = SeekableAnimationReader.of(script::open);
            assertTrue(reader.isSeekable());
            assertEquals(List.of(0L, 100_000L, 200_000L, 300_000L, 400_000L), drain(reader));
            reader.seek(250_000);
            assertEquals(2, script.opens, "a seek before the current position reopens");
            assertEquals(List.of(200_000L, 300_000L, 400_000L), drain(reader));
            reader.seek(-5);
            assertEquals(List.of(0L, 100_000L, 200_000L, 300_000L, 400_000L), drain(reader));
            reader.seek(10_000_000);
            assertEquals(List.of(), drain(reader), "a seek past the end leaves nothing to read");
        }

        @Test
        @DisplayName("seeks forward without reopening")
        void forward() throws Exception {
            var script = new Script(5, -1);
            var reader = SeekableAnimationReader.of(script::open);
            assertEquals(0L, reader.read().timestampMicros());
            reader.seek(310_000);
            assertEquals(1, script.opens);
            assertEquals(300_000L, reader.read().timestampMicros());
            assertEquals(400_000L, reader.read().timestampMicros());
            assertNull(reader.read());
        }
    }

    @Nested
    @DisplayName("interrupted")
    class Interrupted {
        @Test
        @DisplayName("a read made again after its interrupt returns what an uninterrupted read returns")
        void read() throws Exception {
            for (var interruptAt = 0; interruptAt < 6; interruptAt++) {
                var script = new Script(5, -1);
                script.interruptAt = interruptAt;
                var reader = SeekableAnimationReader.of(script::open);
                var times = new ArrayList<Long>();
                while (true) {
                    AnimationFrame frame;
                    try {
                        frame = reader.read();
                    } catch (InterruptedException expected) {
                        continue;
                    }
                    if (frame == null) {
                        break;
                    }
                    times.add(frame.timestampMicros());
                }
                assertEquals(List.of(0L, 100_000L, 200_000L, 300_000L, 400_000L), times, "interrupt at " + interruptAt);
            }
        }

        @Test
        @DisplayName("an interrupted seek leaves the position as it was, and the next call composites from there")
        void seek() throws Exception {
            for (var interruptAt = 2; interruptAt < 5; interruptAt++) {
                var script = new Script(6, -1);
                var reader = SeekableAnimationReader.of(script::open);
                assertEquals(0L, reader.read().timestampMicros());
                assertEquals(100_000L, reader.read().timestampMicros());
                script.interruptAt = interruptAt;
                assertThrows(InterruptedException.class, () -> reader.seek(450_000));
                assertEquals(200_000L, reader.read().timestampMicros(), "interrupt at " + interruptAt);
                reader.seek(450_000);
                assertEquals(List.of(400_000L, 500_000L), drain(reader), "interrupt at " + interruptAt);
            }
        }

        @Test
        @DisplayName("a read interrupted after a seek still returns the frame the seek found")
        void readAfterSeek() throws Exception {
            var script = new Script(5, -1);
            var reader = SeekableAnimationReader.of(script::open);
            reader.seek(150_000);
            script.interruptAt = script.reads;
            assertEquals(100_000L, reader.read().timestampMicros());
            assertThrows(InterruptedException.class, reader::read);
            assertEquals(List.of(200_000L, 300_000L, 400_000L), drain(reader));
        }
    }

    @Nested
    @DisplayName("over a damaged frame")
    class Damaged {
        @Test
        @DisplayName("reports the damage at its frame, and a seek before it reads on from the start")
        void failure() throws Exception {
            var script = new Script(5, 2);
            var reader = SeekableAnimationReader.of(script::open);
            assertEquals(0L, reader.read().timestampMicros());
            assertEquals(100_000L, reader.read().timestampMicros());
            assertThrows(MediaException.Malformed.class, reader::read);
            reader.seek(50_000);
            assertEquals(0L, reader.read().timestampMicros());
            assertEquals(100_000L, reader.read().timestampMicros());
            assertThrows(MediaException.Malformed.class, reader::read);
        }

        @Test
        @DisplayName("a seek past the damage after it was reported fails again")
        void seekPastFailure() throws Exception {
            var script = new Script(5, 2);
            var reader = SeekableAnimationReader.of(script::open);
            reader.read();
            reader.read();
            assertThrows(MediaException.Malformed.class, reader::read);
            assertThrows(MediaException.Malformed.class, () -> reader.seek(350_000));
        }

        @Test
        @DisplayName("a backward seek interrupted after it reopened leaves the damage to be reported again")
        void reopenedThenInterrupted() throws Exception {
            var script = new Script(5, 2);
            var reader = SeekableAnimationReader.of(script::open);
            reader.read();
            reader.read();
            assertThrows(MediaException.Malformed.class, reader::read);
            script.interruptAt = script.reads;
            assertThrows(InterruptedException.class, () -> reader.seek(50_000));
            assertEquals(2, script.opens);
            assertThrows(MediaException.Malformed.class, reader::read);
        }

        @Test
        @DisplayName("an interrupted call after the damage reports it again when made again")
        void interruptedAfterFailure() throws Exception {
            var script = new Script(5, 2);
            var reader = SeekableAnimationReader.of(script::open);
            reader.read();
            reader.read();
            assertThrows(MediaException.Malformed.class, reader::read);
            script.interruptAt = script.reads;
            assertThrows(InterruptedException.class, reader::read);
            assertThrows(MediaException.Malformed.class, reader::read);
        }
    }

    @Nested
    @DisplayName("driven by a composite reader")
    class Driven {
        @Test
        @DisplayName("a seek inside a composite reader's seek that is interrupted afterwards is taken back with it")
        void takenBack() throws Exception {
            var script = new Script(5, -1);
            var reader = SeekableAnimationReader.of(script::open);
            assertEquals(0L, reader.read().timestampMicros());
            assertEquals(100_000L, reader.read().timestampMicros());
            var outer = new ReaderCalls<>(ReaderState.None::new);
            assertThrows(InterruptedException.class, () -> outer.seek(() -> {
                reader.seek(350_000);
                throw new InterruptedException("the composite reader's own step");
            }));
            assertEquals(1, script.opens, "the seek forward did not reopen");
            // the inner seek kept the frame it found, but the state the composite reader put back names the
            // position before it, so the reader catches up from there
            assertEquals(List.of(200_000L, 300_000L, 400_000L), drain(reader),
                    "the reader goes on from where it was before the composite reader's seek");
            assertEquals(2, script.opens, "it reopened its delegate to go back");
        }

        @Test
        @DisplayName("a delegate that holds fewer frames when reopened, as a file cut short meanwhile, ends the"
                + " catching up instead of looping")
        void shrunk() throws Exception {
            var script = new Script(5, -1);
            script.framesAfterReopen = 2;
            var reader = SeekableAnimationReader.of(script::open);
            for (var index = 0; index < 4; index++) {
                assertEquals(index * DURATION, reader.read().timestampMicros());
            }
            var outer = new ReaderCalls<>(ReaderState.None::new);
            assertThrows(InterruptedException.class, () -> outer.seek(() -> {
                reader.seek(0);
                throw new InterruptedException("the composite reader's own step");
            }));
            assertNull(reader.read(), "the frames past the end of the shorter delegate are gone");
            assertNull(reader.read());
        }
    }
}
