package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.internal.caption.Cea608Characters;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoField;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds one packet of the CEA-608 extended data services (XDS, CEA-608-E section 9): information about the program,
 * the channel and the time that line 21 carries in field 2 next to the captions.
 *
 * <p>A packet has a class ({@link Category}), a type within the class and up to 32 informational characters, each
 * from {@code 0x20} to {@code 0x7F}: text in the basic character set of CEA-608, or fields of six bits with bit 6
 * set. {@link XdsDecoder} reads packets from caption data and
 * {@link CaptionEncoder#encode(XdsPacket, long)} writes them. The accessors decode the
 * packets this class knows: the text of the program name, program description, network name, call letters and
 * National Weather Service packets, the content advisory (program rating), the program length and time in show,
 * and the time of day.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param category the class of the packet
 * @param type the type of the packet within its class, from {@code 0x01} to {@code 0x7F}
 * @param data the informational characters, without the null byte that pads an odd count
 */
public record XdsPacket(Category category, int type, byte[] data) {
    /**
     * The most informational characters a packet holds.
     */
    public static final int MAX_DATA = 32;

    /**
     * The type of the program identification number (scheduled start time) of the current and future classes.
     */
    public static final int PROGRAM_IDENTIFICATION = 0x01;

    /**
     * The type of the length and time in show of the current and future classes.
     */
    public static final int PROGRAM_LENGTH = 0x02;

    /**
     * The type of the program name of the current and future classes.
     */
    public static final int PROGRAM_NAME = 0x03;

    /**
     * The type of the program type of the current and future classes.
     */
    public static final int PROGRAM_TYPE = 0x04;

    /**
     * The type of the content advisory of the current and future classes.
     */
    public static final int CONTENT_ADVISORY = 0x05;

    /**
     * The type of the first of the eight program description rows ({@code 0x10} to {@code 0x17}) of the current and
     * future classes.
     */
    public static final int PROGRAM_DESCRIPTION = 0x10;

    /**
     * The type of the network name of the channel class.
     */
    public static final int NETWORK_NAME = 0x01;

    /**
     * The type of the call letters and native channel of the channel class.
     */
    public static final int CALL_LETTERS = 0x02;

    /**
     * The type of the time of day of the miscellaneous class.
     */
    public static final int TIME_OF_DAY = 0x01;

    /**
     * The type of the National Weather Service code of the public service class.
     */
    public static final int WEATHER_CODE = 0x01;

    /**
     * The type of the National Weather Service message of the public service class.
     */
    public static final int WEATHER_MESSAGE = 0x02;

    /**
     * Enumerates the classes of packets, each with the control code that starts its packets.
     */
    public enum Category {
        /**
         * Information about the program being transmitted.
         */
        CURRENT(0x01),

        /**
         * Information about a program to come.
         */
        FUTURE(0x03),

        /**
         * Information about the channel.
         */
        CHANNEL(0x05),

        /**
         * Other information, such as the time of day.
         */
        MISCELLANEOUS(0x07),

        /**
         * Public service messages, such as weather warnings.
         */
        PUBLIC_SERVICE(0x09),

        /**
         * The reserved class.
         */
        RESERVED(0x0B),

        /**
         * Private data.
         */
        PRIVATE_DATA(0x0D);

        private final int start;

        Category(int start) {
            this.start = start;
        }

        /**
         * Returns the control code that starts the packets of the class; the code after it continues them.
         *
         * @return the start code, odd, from {@code 0x01} to {@code 0x0D}
         */
        public int startCode() {
            return start;
        }

        /**
         * Returns the class of a start or continue code.
         *
         * @param code the code, {@code 0x01} to {@code 0x0E}
         * @return the class
         * @throws IllegalArgumentException if the code is out of range
         */
        public static Category of(int code) {
            if (code < 0x01 || code > 0x0E) {
                throw new IllegalArgumentException("invalid XDS class code " + code);
            }
            return values()[(code - 1) / 2];
        }
    }

    /**
     * Holds a content advisory: a program rating in one of the rating systems of CEA-608-E (EIA-744).
     *
     * @param system the rating system
     * @param level the rating within its system, 0 to 7, as {@link #rating()} names it
     * @param dialogue whether the program has suggestive dialogue ({@code D}, U.S. TV only)
     * @param language whether the program has coarse language ({@code L}, U.S. TV only)
     * @param sexualContent whether the program has sexual situations ({@code S}, U.S. TV only)
     * @param violence whether the program has violence ({@code V}, or fantasy violence {@code FV} for
     * {@code TV-Y7}; U.S. TV only)
     */
    public record ContentAdvisory(RatingSystem system, int level, boolean dialogue, boolean language,
                                  boolean sexualContent, boolean violence) {
        private static final String[] MPA = {"N/A", "G", "PG", "PG-13", "R", "NC-17", "X", "Not Rated"};
        private static final String[] US_TV = {"None", "TV-Y", "TV-Y7", "TV-G", "TV-PG", "TV-14", "TV-MA",
                "None"};
        private static final String[] CANADIAN_ENGLISH = {"E", "C", "C8+", "G", "PG", "14+", "18+", "Invalid"};
        private static final String[] CANADIAN_FRENCH = {"E", "G", "8 ans +", "13 ans +", "16 ans +", "18 ans +",
                "Invalid", "Invalid"};

        /**
         * Validates the advisory.
         *
         * @throws IllegalArgumentException if the level is not from 0 to 7, or a flag is set outside the U.S. TV
         * system
         */
        public ContentAdvisory {
            Objects.requireNonNull(system, "system");
            if (level < 0 || level > 7) {
                throw new IllegalArgumentException("invalid rating level " + level);
            }
            if (system != RatingSystem.US_TV && (dialogue || language || sexualContent || violence)) {
                throw new IllegalArgumentException("only U.S. TV ratings have content flags");
            }
        }

        /**
         * Returns the name of the rating, such as {@code PG-13}, {@code TV-14}, {@code 14+} or {@code 13 ans +},
         * without the content flags.
         *
         * @return the name
         */
        public String rating() {
            return (switch (system) {
                case MPA -> MPA;
                case US_TV -> US_TV;
                case CANADIAN_ENGLISH -> CANADIAN_ENGLISH;
                case CANADIAN_FRENCH -> CANADIAN_FRENCH;
            })[level];
        }

        @Override
        public String toString() {
            var flags = new StringBuilder();
            if (dialogue) {
                flags.append('D');
            }
            if (language) {
                flags.append('L');
            }
            if (sexualContent) {
                flags.append('S');
            }
            if (violence) {
                flags.append(level == 2 ? "FV" : "V");
            }
            return rating() + (flags.isEmpty() ? "" : "-" + flags);
        }
    }

    /**
     * Enumerates the rating systems of content advisories.
     */
    public enum RatingSystem {
        /**
         * The Motion Picture Association ratings.
         */
        MPA,

        /**
         * The U.S. TV Parental Guidelines.
         */
        US_TV,

        /**
         * The Canadian English language ratings.
         */
        CANADIAN_ENGLISH,

        /**
         * The Canadian French language ratings.
         */
        CANADIAN_FRENCH
    }

    /**
     * Validates the packet and copies its data.
     *
     * @throws IllegalArgumentException if the type is out of range, or the data is longer than
     * {@link #MAX_DATA} or holds a byte out of {@code 0x20} to {@code 0x7F}
     */
    public XdsPacket {
        Objects.requireNonNull(category, "category");
        data = Objects.requireNonNull(data, "data").clone();
        if (type < 0x01 || type > 0x7F) {
            throw new IllegalArgumentException("invalid XDS type " + type);
        }
        if (data.length > MAX_DATA) {
            throw new IllegalArgumentException("an XDS packet holds at most " + MAX_DATA + " characters, not "
                    + data.length);
        }
        for (var value : data) {
            if (value < 0x20) {
                throw new IllegalArgumentException("invalid XDS character 0x" + Integer.toHexString(value & 0xFF));
            }
        }
    }

    /**
     * Returns a packet of text: a program name, a program description row, a network name, call letters or a
     * National Weather Service packet.
     *
     * @param category the class of the packet
     * @param type the type of the packet
     * @param text the text, in the basic character set of CEA-608 (the ASCII apostrophe is sent as the set's
     * apostrophe), at most 32 characters
     * @return the packet
     * @throws IllegalArgumentException if the text is longer than 32 characters or holds a character the basic
     * character set lacks, or the type is out of range
     */
    public static XdsPacket text(Category category, int type, String text) {
        Objects.requireNonNull(text, "text");
        var data = new byte[text.length()];
        for (var index = 0; index < text.length(); index++) {
            var code = Cea608Characters.basicCode(text.charAt(index));
            if (code < 0) {
                throw new IllegalArgumentException("the CEA-608 basic character set has no '" + text.charAt(index)
                        + "'");
            }
            data[index] = (byte) code;
        }
        return new XdsPacket(category, type, data);
    }

    /**
     * Returns the program name packet of the current program.
     *
     * @param name the name, at most 32 characters of the basic character set
     * @return the packet
     * @throws IllegalArgumentException if the name is too long or holds a character the set lacks
     */
    public static XdsPacket programName(String name) {
        return text(Category.CURRENT, PROGRAM_NAME, name);
    }

    /**
     * Returns the network name packet of the channel.
     *
     * @param name the name, at most 32 characters of the basic character set
     * @return the packet
     * @throws IllegalArgumentException if the name is too long or holds a character the set lacks
     */
    public static XdsPacket networkName(String name) {
        return text(Category.CHANNEL, NETWORK_NAME, name);
    }

    /**
     * Returns the content advisory packet of a program.
     *
     * @param category {@link Category#CURRENT} or {@link Category#FUTURE}
     * @param advisory the rating
     * @return the packet
     */
    public static XdsPacket contentAdvisory(Category category, ContentAdvisory advisory) {
        Objects.requireNonNull(advisory, "advisory");
        var system = switch (advisory.system()) {
            case MPA -> 0;
            case US_TV -> 1;
            case CANADIAN_ENGLISH, CANADIAN_FRENCH -> 3;
        };
        var first = 0x40 | system << 3;
        var second = 0x40;
        switch (advisory.system()) {
            case MPA -> first |= advisory.level();
            case US_TV -> {
                first |= advisory.dialogue() ? 0x20 : 0;
                second |= (advisory.violence() ? 0x20 : 0) | (advisory.sexualContent() ? 0x10 : 0)
                        | (advisory.language() ? 0x08 : 0) | advisory.level();
            }
            case CANADIAN_ENGLISH -> second |= advisory.level();
            case CANADIAN_FRENCH -> {
                first |= 0x20;
                second |= advisory.level();
            }
        }
        return new XdsPacket(category, CONTENT_ADVISORY, new byte[]{(byte) first, (byte) second});
    }

    /**
     * Returns the time of day packet of a time.
     *
     * @param time the time, from 1990 to 2053, in whole minutes (the seconds are left out and the packet says they
     * restart from zero)
     * @return the packet
     * @throws IllegalArgumentException if the time is out of range
     */
    public static XdsPacket timeOfDay(Instant time) {
        var utc = LocalDateTime.ofInstant(Objects.requireNonNull(time, "time"), ZoneOffset.UTC);
        if (utc.getYear() < 1990 || utc.getYear() > 2053) {
            throw new IllegalArgumentException("the XDS time of day spans 1990 to 2053, not " + utc.getYear());
        }
        var day = utc.getDayOfWeek().getValue() % 7 + 1;
        return new XdsPacket(Category.MISCELLANEOUS, TIME_OF_DAY, new byte[]{(byte) (0x40 | utc.getMinute()),
                (byte) (0x40 | utc.getHour()), (byte) (0x40 | utc.getDayOfMonth()),
                (byte) (0x40 | 0x20 | utc.getMonthValue()), (byte) (0x40 | day), (byte) (0x40 | utc.getYear() - 1990)});
    }

    /**
     * Returns the text of a packet of text: a program name, a program description row, a network name, call letters,
     * or a National Weather Service code or message.
     *
     * @return the text, its characters read in the basic character set of CEA-608; empty for another packet
     */
    public Optional<String> text() {
        var textual = switch (category) {
            case CURRENT, FUTURE -> type == PROGRAM_NAME || type >= PROGRAM_DESCRIPTION && type <= 0x17;
            case CHANNEL -> type == NETWORK_NAME || type == CALL_LETTERS;
            case PUBLIC_SERVICE -> type == WEATHER_CODE || type == WEATHER_MESSAGE;
            default -> false;
        };
        if (!textual) {
            return Optional.empty();
        }
        var text = new StringBuilder();
        for (var value : data) {
            text.append(Cea608Characters.basic(value & 0x7F));
        }
        return Optional.of(text.toString().strip());
    }

    /**
     * Returns the content advisory of a content advisory packet.
     *
     * @return the rating; empty for another packet, one too short, or one of a reserved rating system
     */
    public Optional<ContentAdvisory> contentAdvisory() {
        if ((category != Category.CURRENT && category != Category.FUTURE) || type != CONTENT_ADVISORY
                || data.length < 2) {
            return Optional.empty();
        }
        var first = data[0] & 0x3F;
        var second = data[1] & 0x3F;
        var system = first >> 3 & 3;
        return Optional.ofNullable(switch (system) {
            case 0, 2 -> new ContentAdvisory(RatingSystem.MPA, first & 7, false, false, false, false);
            case 1 -> new ContentAdvisory(RatingSystem.US_TV, second & 7, (first & 0x20) != 0, (second & 0x08) != 0,
                    (second & 0x10) != 0, (second & 0x20) != 0);
            default -> {
                var region = ((second & 0x08) != 0 ? 2 : 0) | ((first & 0x20) != 0 ? 1 : 0);
                yield switch (region) {
                    case 0 -> new ContentAdvisory(RatingSystem.CANADIAN_ENGLISH, second & 7, false, false, false,
                            false);
                    case 1 -> new ContentAdvisory(RatingSystem.CANADIAN_FRENCH, second & 7, false, false, false,
                            false);
                    default -> null;
                };
            }
        });
    }

    /**
     * Returns the length of the program of a length and time in show packet.
     *
     * @return the scheduled length; empty for another packet or one too short
     */
    public Optional<Duration> programLength() {
        if ((category != Category.CURRENT && category != Category.FUTURE) || type != PROGRAM_LENGTH
                || data.length < 2) {
            return Optional.empty();
        }
        return Optional.of(Duration.ofHours(data[1] & 0x3F).plusMinutes(data[0] & 0x3F));
    }

    /**
     * Returns the time elapsed in the program of a length and time in show packet.
     *
     * @return the time elapsed, with its seconds when the packet has them; empty for another packet or one without
     * the elapsed time
     */
    public Optional<Duration> elapsedTime() {
        if ((category != Category.CURRENT && category != Category.FUTURE) || type != PROGRAM_LENGTH
                || data.length < 4) {
            return Optional.empty();
        }
        var elapsed = Duration.ofHours(data[3] & 0x3F).plusMinutes(data[2] & 0x3F);
        return Optional.of(data.length >= 5 ? elapsed.plusSeconds(data[4] & 0x3F) : elapsed);
    }

    /**
     * Returns the time of a time of day packet, in Coordinated Universal Time.
     *
     * @return the time, to the minute; empty for another packet, one too short or one of an impossible date
     */
    public Optional<Instant> timeOfDay() {
        if (category != Category.MISCELLANEOUS || type != TIME_OF_DAY || data.length < 6) {
            return Optional.empty();
        }
        var minute = data[0] & 0x3F;
        var hour = data[1] & 0x1F;
        var date = data[2] & 0x1F;
        var month = data[3] & 0x0F;
        var year = 1990 + (data[5] & 0x3F);
        if (!ChronoField.MINUTE_OF_HOUR.range().isValidValue(minute)
                || !ChronoField.HOUR_OF_DAY.range().isValidValue(hour)
                || !ChronoField.MONTH_OF_YEAR.range().isValidValue(month)
                || date < 1 || date > YearMonth.of(year, month).lengthOfMonth()) {
            return Optional.empty();
        }
        return Optional.of(LocalDateTime.of(year, month, date, hour, minute).toInstant(ZoneOffset.UTC));
    }

    /**
     * Returns the day of the week of a time of day packet.
     *
     * @return the day; empty for another packet, one too short or one without a valid day
     */
    public Optional<DayOfWeek> dayOfWeek() {
        if (category != Category.MISCELLANEOUS || type != TIME_OF_DAY || data.length < 5) {
            return Optional.empty();
        }
        var day = data[4] & 7;
        return day == 0 ? Optional.empty() : Optional.of(DayOfWeek.of(day == 1 ? 7 : day - 1));
    }

    /**
     * Returns the informational characters.
     *
     * @return a copy of the data
     */
    @Override
    public byte[] data() {
        return data.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof XdsPacket packet && packet.category == category && packet.type == type
                && Arrays.equals(packet.data, data);
    }

    @Override
    public int hashCode() {
        return (category.hashCode() * 31 + type) * 31 + Arrays.hashCode(data);
    }

    @Override
    public String toString() {
        var description = text().map(text -> "\"" + text + "\"")
                .or(() -> contentAdvisory().map(ContentAdvisory::toString))
                .or(() -> timeOfDay().map(Instant::toString))
                .orElseGet(() -> HexFormat.of().formatHex(data));
        return "XdsPacket[" + category + " 0x" + Integer.toHexString(type) + " " + description + "]";
    }
}
