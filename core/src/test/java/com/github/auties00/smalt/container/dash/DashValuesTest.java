package com.github.auties00.smalt.container.dash;

import com.github.auties00.smalt.container.ProtectionSystem;
import com.github.auties00.smalt.testkit.ValueContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The value types of DASH reading: a content protection descriptor and the demuxer options compare, hash and
 * print every component and setting.
 */
@DisplayName("DASH values")
final class DashValuesTest {
    private static final UUID WIDEVINE = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed");

    private static final byte[] KEY = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");

    private static ProtectionSystem system(byte data) {
        return ProtectionSystem.of(WIDEVINE, List.of(KEY), new byte[]{data});
    }

    @Test
    @DisplayName("a content protection descriptor compares by scheme, value, default key and protection system")
    void protection() throws Exception {
        var other = KEY.clone();
        other[15] ^= 1;
        ValueContract.check(() -> ContentProtection.of(ContentProtection.MP4_PROTECTION, "cenc", KEY, system((byte) 1)),
                List.of(ContentProtection.of("urn:uuid:" + WIDEVINE, "cenc", KEY, system((byte) 1)),
                        ContentProtection.of(ContentProtection.MP4_PROTECTION, "cbcs", KEY, system((byte) 1)),
                        ContentProtection.of(ContentProtection.MP4_PROTECTION, null, KEY, system((byte) 1)),
                        ContentProtection.of(ContentProtection.MP4_PROTECTION, "cenc", other, system((byte) 1)),
                        ContentProtection.of(ContentProtection.MP4_PROTECTION, "cenc", null, system((byte) 1)),
                        ContentProtection.of(ContentProtection.MP4_PROTECTION, "cenc", KEY, system((byte) 2)),
                        ContentProtection.of(ContentProtection.MP4_PROTECTION, "cenc", KEY, null)));
        var full = ContentProtection.of(ContentProtection.MP4_PROTECTION, "cenc", KEY, system((byte) 1)).toString();
        assertTrue(full.contains("value=cenc") && full.contains("defaultKeyId=00112233445566778899aabbccddeeff")
                && full.contains("protectionSystem="), full);
        var bare = ContentProtection.of(ContentProtection.MP4_PROTECTION, null, null, null).toString();
        assertEquals("ContentProtection[schemeIdUri=" + ContentProtection.MP4_PROTECTION + "]", bare);
        assertThrows(IllegalArgumentException.class,
                () -> ContentProtection.of(ContentProtection.MP4_PROTECTION, null, new byte[8], null));
    }

    @Test
    @DisplayName("a descriptor copies its key, so changing the array given or returned changes nothing")
    void copies() {
        var key = KEY.clone();
        var protection = ContentProtection.of(ContentProtection.MP4_PROTECTION, null, key, null);
        key[0] = 9;
        assertEquals(KEY[0], protection.defaultKeyId().orElseThrow()[0]);
        protection.defaultKeyId().orElseThrow()[1] = 9;
        assertEquals(KEY[1], protection.defaultKeyId().orElseThrow()[1]);
    }

    @Test
    @DisplayName("the demuxer options compare, hash and print every setting")
    void options() throws Exception {
        var clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
        DashDemuxerOptions.Sleeper sleeper = micros -> {
        };
        var selector = DashDemuxerOptions.RepresentationSelector.lowestBandwidth();
        var base = DashDemuxerOptions.builder().representationSelector(selector).preferredLanguages(List.of("en"))
                .followLive(true).liveFromFirstSegment(true).liveStallTimeout(Duration.ofSeconds(5)).sleeper(sleeper)
                .clock(clock);
        ValueContract.check(base::build, List.of(
                base.build().toBuilder().allRepresentations().build(),
                base.build().toBuilder().representationSelector(
                        DashDemuxerOptions.RepresentationSelector.highestBandwidth()).build(),
                base.build().toBuilder().preferredLanguages(List.of("it")).build(),
                base.build().toBuilder().followLive(false).build(),
                base.build().toBuilder().liveFromFirstSegment(false).build(),
                base.build().toBuilder().liveStallTimeout(Duration.ofSeconds(6)).build(),
                base.build().toBuilder().automaticLiveStallTimeout().build(),
                base.build().toBuilder().sleeper(micros -> {
                }).build(),
                base.build().toBuilder().clock(Clock.fixed(Instant.EPOCH.plusSeconds(1), ZoneOffset.UTC)).build()));
        var text = base.build().toString();
        assertTrue(text.contains("languages=[en]") && text.contains("live=true") && text.contains("PT5S"), text);
        var automatic = DashDemuxerOptions.defaults().toString();
        assertTrue(automatic.contains("representation=all") && automatic.contains("liveStallTimeout=automatic"),
                automatic);
        assertFalse(DashDemuxerOptions.defaults().equals(base.build()));
    }
}
