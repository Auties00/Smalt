/* Ports HarfBuzz 15.0.0 (hb-ot-shaper-hebrew.cc). Copyright the HarfBuzz authors (COPYING); "Old MIT" License.
 * Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

/**
 * Shapes Hebrew as HarfBuzz's (MIT License) Hebrew shaper does: {@code GPOS} applies only when selected
 * under the {@code hebr} script; for a font without a {@code mark} feature, a letter and a point compose
 * into the presentation form (U+FB1D to U+FB4E) the font has, also the forms canonical composition
 * excludes; and a patah or qamats followed by a sheva or hiriq and then a meteg or a point below swaps
 * the last two, as Uniscribe orders them.
 */
final class HebrewShaper extends ComplexShaper {
    static final HebrewShaper INSTANCE = new HebrewShaper();

    /**
     * The presentation forms with dagesh of U+05D0 to U+05EA, 0 where none is encoded.
     */
    private static final int[] DAGESH_FORMS = {0xFB30, 0xFB31, 0xFB32, 0xFB33, 0xFB34, 0xFB35, 0xFB36, 0x0000,
            0xFB38, 0xFB39, 0xFB3A, 0xFB3B, 0xFB3C, 0x0000, 0xFB3E, 0x0000, 0xFB40, 0xFB41, 0x0000, 0xFB43, 0xFB44,
            0x0000, 0xFB46, 0xFB47, 0xFB48, 0xFB49, 0xFB4A};

    private HebrewShaper() {
    }

    @Override
    String gposTag() {
        return "hebr";
    }

    @Override
    int compose(ShapePlan plan, int first, int second) {
        var composed = compose(first, second);
        if (composed >= 0 || plan.hasGposMark) {
            return composed;
        }
        return switch (second) {
            case 0x05B4 -> first == 0x05D9 ? 0xFB1D : -1;
            case 0x05B7 -> first == 0x05F2 ? 0xFB1F : first == 0x05D0 ? 0xFB2E : -1;
            case 0x05B8 -> first == 0x05D0 ? 0xFB2F : -1;
            case 0x05B9 -> first == 0x05D5 ? 0xFB4B : -1;
            case 0x05BC -> {
                if (first >= 0x05D0 && first <= 0x05EA) {
                    var form = DAGESH_FORMS[first - 0x05D0];
                    yield form != 0 ? form : -1;
                }
                yield first == 0xFB2A ? 0xFB2C : first == 0xFB2B ? 0xFB2D : -1;
            }
            case 0x05BF -> switch (first) {
                case 0x05D1 -> 0xFB4C;
                case 0x05DB -> 0xFB4D;
                case 0x05E4 -> 0xFB4E;
                default -> -1;
            };
            case 0x05C1 -> first == 0x05E9 ? 0xFB2A : first == 0xFB49 ? 0xFB2C : -1;
            case 0x05C2 -> first == 0x05E9 ? 0xFB2B : first == 0xFB49 ? 0xFB2D : -1;
            default -> -1;
        };
    }

    @Override
    void reorderMarks(ShapePlan plan, ShapeBuffer buffer, int start, int end) {
        for (var index = start + 2; index < end; index++) {
            var c0 = buffer.combiningClass(index - 2);
            var c1 = buffer.combiningClass(index - 1);
            var c2 = buffer.combiningClass(index);
            if ((c0 == Shaper.modifiedValue(17) || c0 == Shaper.modifiedValue(18))
                    && (c1 == Shaper.modifiedValue(10) || c1 == Shaper.modifiedValue(14))
                    && (c2 == Shaper.modifiedValue(22) || c2 == 220)) {
                buffer.mergeClusters(index - 1, index + 1);
                buffer.swap(index - 1, index);
                break;
            }
        }
    }
}
