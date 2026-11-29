package com.github.auties00.smalt.audio.ac3.internal;

import com.github.auties00.smalt.internal.bits.MsbBitReader;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the syntax of the object audio payloads of ETSI TS 103 420 on every frame of Dolby's JOC streams: each EMDF
 * payload is byte-sized, so a parser that reads the joint object coding side information or the object audio
 * metadata with a wrong field width, order or condition ends anywhere but within the last byte of the payload.
 */
class ObjectPayloadsTest {
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"audio/Living-Room-Atmos_6ch_640kbps_ddp_joc.ec3",
            "audio/Silent-Atmos_6ch_448kbps_ddp_joc.ec3", "audio/Silent-Atmos_6ch_640kbps_ddp_joc.ec3",
            "audio/AVSync_6ch_640kbps_25fps_ddp_joc.ec3"})
    @DisplayName("parse the side information and the metadata of every frame to the end of their payloads")
    void payloads(String member) throws IOException {
        var data = Files.readAllBytes(Conformance.archive("dolby-ddp-odk-1.4.1-audio").member(member));
        var decoder = new FrameDecoder(Ac3Kernels.INSTANCE);
        var joc = new JointObjectCoding();
        var metadata = new ObjectAudioMetadata();
        var frames = 0;
        var position = 0;
        while (position + 6 <= data.length) {
            var length = ((((data[position + 2] & 0x07) << 8) | (data[position + 3] & 0xFF)) + 1) * 2;
            if (position + length > data.length) {
                break;
            }
            assertTrue(decoder.parse(data, position, length, false, true));
            assertTrue(decoder.valid(), "frame " + frames);
            var reader = new MsbBitReader(data, position, length);
            var payloads = new ArrayList<Emdf.Payload>();
            var found = false;
            for (var field = 0; field < decoder.skipFields() && !found; field++) {
                var start = decoder.skipFieldStart(field);
                found = Emdf.find(reader, start, start + 8L * decoder.skipFieldLength(field), payloads);
            }
            assertTrue(found, "frame " + frames + " has no EMDF container");
            var parsed = 0;
            for (var payload : payloads) {
                var end = payload.bitPosition() + 8L * payload.bytes();
                reader.seek(payload.bitPosition());
                if (payload.id() == Emdf.JOINT_OBJECT_CODING) {
                    assertTrue(joc.parse(reader, end), "frame " + frames + " JOC");
                    assertEquals(15, joc.objects());
                    assertEquals(5, joc.channels());
                } else if (payload.id() == Emdf.OBJECT_AUDIO_METADATA) {
                    assertTrue(metadata.parse(reader, end, payload.sampleOffset()), "frame " + frames + " OAMD");
                    assertEquals(16, metadata.objects());
                    assertTrue(metadata.updates() >= 1);
                } else {
                    continue;
                }
                var left = end - reader.bitPosition();
                assertTrue(left >= 0 && left < 8, "frame " + frames + " payload " + payload.id() + ": " + left
                        + " bits left");
                parsed++;
            }
            assertEquals(2, parsed, "frame " + frames);
            frames++;
            position += length;
        }
        assertTrue(frames > 1000, frames + " frames");
    }
}
