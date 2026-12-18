package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.testkit.BuilderVariants;
import com.github.auties00.smalt.testkit.ValueContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("metadata values")
class MetadataValuesTest {
    @Test
    @DisplayName("TagWriteOptions compare every setting and survive toBuilder")
    void tagWriteOptions() throws Exception {
        var variants = new ArrayList<TagWriteOptions>(BuilderVariants.of(
                () -> TagWriteOptions.defaults().toBuilder(), TagWriteOptions.Builder::build, 3));
        variants.add(TagWriteOptions.defaults().toBuilder().limits(MediaLimits.builder().maxDepth(3).build()).build());
        ValueContract.check(TagWriteOptions::defaults, variants);
        var padded = TagWriteOptions.builder().padding(TagWriteOptions.MAX_PADDING).build();
        assertEquals(TagWriteOptions.MAX_PADDING, padded.padding());
        assertEquals(padded, padded.toBuilder().build());
    }

    @Test
    @DisplayName("Matroska simple tags compare name, language, default flag, value and children")
    void simpleTags() throws Exception {
        var child = MatroskaTag.SimpleTag.text("URL", "https://example.org");
        ValueContract.check(() -> MatroskaTag.SimpleTag.text("TITLE", "Smalt"), List.of(
                MatroskaTag.SimpleTag.text("ARTIST", "Smalt"),
                MatroskaTag.SimpleTag.text("TITLE", "Other"),
                MatroskaTag.SimpleTag.text("TITLE", "Smalt").withLanguage("fre"),
                MatroskaTag.SimpleTag.text("TITLE", "Smalt").withDefaultLanguage(false),
                MatroskaTag.SimpleTag.binary("TITLE", new byte[]{1}),
                MatroskaTag.SimpleTag.text("TITLE", "Smalt").withChildren(List.of(child))));
        ValueContract.check(() -> MatroskaTag.SimpleTag.binary("COVER", new byte[]{1, 2}), List.of(
                MatroskaTag.SimpleTag.binary("COVER", new byte[]{1, 3}),
                MatroskaTag.SimpleTag.binary("COVER", new byte[0])));
    }

    @Test
    @DisplayName("Matroska targets are global only when they name no track, edition, chapter or attachment")
    void targets() {
        assertTrue(MatroskaTag.Targets.of(50).global());
        var none = List.<Long>of();
        var one = List.of(7L);
        assertFalse(new MatroskaTag.Targets(50, Optional.empty(), one, none, none, none).global());
        assertFalse(new MatroskaTag.Targets(50, Optional.empty(), none, one, none, none).global());
        assertFalse(new MatroskaTag.Targets(50, Optional.empty(), none, none, one, none).global());
        assertFalse(new MatroskaTag.Targets(50, Optional.empty(), none, none, none, one).global());
    }

    @Test
    @DisplayName("ID3 private frames compare owner and data by content, and copy the data")
    void privateFrames() throws Exception {
        ValueContract.check(() -> new TimedId3.PrivateFrame("com.example", new byte[]{1, 2}), List.of(
                new TimedId3.PrivateFrame("org.example", new byte[]{1, 2}),
                new TimedId3.PrivateFrame("com.example", new byte[]{1, 3})));
        var data = new byte[]{4};
        var frame = new TimedId3.PrivateFrame("owner", data);
        data[0] = 5;
        frame.data()[0] = 6;
        assertEquals(4, frame.data()[0]);
    }
}
