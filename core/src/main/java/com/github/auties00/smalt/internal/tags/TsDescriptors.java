package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.track.TrackDisposition;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.header.Crc32Mpeg;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Set;

/**
 * Encodes and decodes the metadata an MPEG transport stream holds: in a program map entry, the name of a track as an
 * ATSC A/65 component name descriptor and its {@code audio_type} in the ISO 639 language descriptor (ISO/IEC 13818-1
 * clause 2.6.18); for a program, the name and provider of its service in the DVB service description table (ETSI
 * EN 300 468 clause 5.2.3) as a service descriptor, whose strings are coded as Annex A of that standard defines.
 */
public final class TsDescriptors {
    /**
     * The tag of the ISO 639 language descriptor.
     */
    public static final int LANGUAGE = 0x0A;

    /**
     * The tag of the ATSC component name descriptor.
     */
    public static final int COMPONENT_NAME = 0xA3;

    /**
     * The {@code descriptor_tag_extension} of the DVB TTML subtitling descriptor (ETSI EN 303 560 clause 5.2.1.1).
     */
    public static final int TTML_SUBTITLING = 0x20;

    /**
     * The ISO 639-2 code of an undetermined language.
     */
    public static final String UNDETERMINED = "und";

    /**
     * The largest string one segment of a component name descriptor holds, in bytes: the 255 bytes of a
     * descriptor less the 8 of its string structure.
     */
    private static final int MAX_NAME_BYTES = 247;

    /**
     * The PID of the DVB service description table.
     */
    public static final int SDT_PID = 0x11;

    /**
     * The {@code table_id} of a service description section of the actual transport stream.
     */
    public static final int SDT_TABLE = 0x42;

    /**
     * The tag of the DVB service descriptor.
     */
    public static final int SERVICE = 0x48;

    /**
     * The {@code service_type} of a digital television service.
     */
    public static final int TELEVISION_SERVICE = 0x01;

    /**
     * The {@code service_type} of a digital radio sound service.
     */
    public static final int RADIO_SERVICE = 0x02;

    /**
     * The {@code service_type} of a data broadcast service.
     */
    public static final int DATA_SERVICE = 0x0C;

    /**
     * The largest {@code section_length} of a service description section (ETSI EN 300 468 clause 5.2.3).
     */
    private static final int MAX_SDT_SECTION_LENGTH = 1021;

    /**
     * The {@code running_status} of a running service.
     */
    private static final int RUNNING = 4;

    /**
     * The characters of the bytes {@code 0xA0} to {@code 0xFF} of the default DVB character table (ISO/IEC 6937),
     * {@code U+FFFF} for the non-spacing diacritical marks and the unused positions.
     */
    private static final String ISO6937_HIGH = " ¡¢£$¥#§¤‘“«←↑→↓"
            + "°±²³×µ¶·÷’”»¼½¾¿"
            + "￿￿￿￿￿￿￿￿￿￿￿￿￿￿￿￿"
            + "―¹®©™♪¬¦￿￿￿￿⅛⅜⅝⅞"
            + "ΩÆĐªĦ￿ĲĿŁØŒºÞŦŊŉ"
            + "ĸæđðħıĳŀłøœßþŧŋ­";

    /**
     * The combining characters of the non-spacing diacritical marks {@code 0xC0} to {@code 0xCF} of ISO/IEC 6937,
     * {@code U+FFFF} for the unused positions.
     */
    private static final String ISO6937_DIACRITICS = "￿̀́̂̃̄̆̇̈￿"
            + "̧̊￿̨̋̌";

    private TsDescriptors() {
        throw new AssertionError();
    }

    /**
     * Returns the {@code audio_type} that stores the dispositions of an audio track.
     *
     * @param disposition the dispositions
     * @return 1 for {@link TrackDisposition#CLEAN_EFFECTS}, 2 for {@link TrackDisposition#HEARING_IMPAIRED}, 3 for
     * {@link TrackDisposition#VISUAL_IMPAIRED}, the first of them in that order, or 0 (undefined)
     */
    public static int audioType(Set<TrackDisposition> disposition) {
        return disposition.contains(TrackDisposition.CLEAN_EFFECTS) ? 1
                : disposition.contains(TrackDisposition.HEARING_IMPAIRED) ? 2
                : disposition.contains(TrackDisposition.VISUAL_IMPAIRED) ? 3 : 0;
    }

    /**
     * Returns the dispositions an {@code audio_type} names.
     *
     * @param audioType the {@code audio_type}, or {@code -1} when the entry has none
     * @return the dispositions, empty for 0, a reserved value or none
     */
    public static Set<TrackDisposition> dispositions(int audioType) {
        return switch (audioType) {
            case 1 -> Set.of(TrackDisposition.CLEAN_EFFECTS);
            case 2 -> Set.of(TrackDisposition.HEARING_IMPAIRED);
            case 3 -> Set.of(TrackDisposition.VISUAL_IMPAIRED);
            default -> Set.of();
        };
    }

    /**
     * Returns the dispositions the first entry of a DVB subtitling descriptor (ETSI EN 300 468 clause 6.2.41)
     * names: {@link TrackDisposition#HEARING_IMPAIRED} for a {@code subtitling_type} of {@code 0x20} to
     * {@code 0x25}, the DVB subtitles for the hard of hearing of Table 26 (component type of stream content
     * {@code 0x3}).
     *
     * @param body the body of the descriptor, or {@code null} when the stream has none
     * @return the dispositions, empty for other subtitles, an empty descriptor or none
     */
    public static Set<TrackDisposition> subtitlingDispositions(byte[] body) {
        if (body == null || body.length < 4) {
            return Set.of();
        }
        var type = body[3] & 0xFF;
        return type >= 0x20 && type <= 0x25 ? Set.of(TrackDisposition.HEARING_IMPAIRED) : Set.of();
    }

    /**
     * Returns the dispositions the first entry of a DVB teletext descriptor (ETSI EN 300 468 clause 6.2.43) names:
     * {@link TrackDisposition#HEARING_IMPAIRED} for a {@code teletext_type} of {@code 0x05}, a teletext subtitle
     * page for hearing impaired people (Table 94).
     *
     * @param body the body of the descriptor, or {@code null} when the stream has none
     * @return the dispositions, empty for other pages, an empty descriptor or none
     */
    public static Set<TrackDisposition> teletextDispositions(byte[] body) {
        if (body == null || body.length < 4) {
            return Set.of();
        }
        return (body[3] & 0xFF) >>> 3 == 0x05 ? Set.of(TrackDisposition.HEARING_IMPAIRED) : Set.of();
    }

    /**
     * Builds a DVB TTML subtitling descriptor (ETSI EN 303 560 clause 5.2.1.1, Table 1): the extension descriptor
     * (tag {@code 0x7F}, extension tag {@code 0x20}) with the language, a {@code subtitle_purpose} from the
     * dispositions ({@code 0x10} hard-of-hearing for {@link TrackDisposition#HEARING_IMPAIRED} or
     * {@link TrackDisposition#CAPTIONS}, else {@code 0x30} audio-description for
     * {@link TrackDisposition#DESCRIPTIONS}, else {@code 0x31} content-related-commentary for
     * {@link TrackDisposition#COMMENTARY}, else {@code 0x00} same-lang-dialogue), an unknown {@code TTS_suitability},
     * one {@code dvb_ttml_profile}, no qualifier, no essential fonts, and the name as the service text when it fits
     * the descriptor.
     *
     * @param language the ISO 639-2 language code of three letters
     * @param dispositions the dispositions of the track
     * @param profile the {@code dvb_ttml_profile} (Table 5): {@code 0x00} the default conformance point, {@code 0x01}
     * the IMSC1 text profile, {@code 0x02} EBU-TT-D
     * @param name the service name, empty for none
     * @return the whole descriptor, tag and length included
     */
    public static byte[] ttmlSubtitling(String language, Set<TrackDisposition> dispositions, int profile, String name) {
        var purpose = dispositions.contains(TrackDisposition.HEARING_IMPAIRED)
                || dispositions.contains(TrackDisposition.CAPTIONS) ? 0x10
                : dispositions.contains(TrackDisposition.DESCRIPTIONS) ? 0x30
                : dispositions.contains(TrackDisposition.COMMENTARY) ? 0x31 : 0x00;
        var text = dvbText(name);
        if (text.length > 255 - 8) {
            text = new byte[0];
        }
        var out = new ByteWriter(10 + text.length);
        out.u8(0x7F);
        out.u8(8 + text.length);
        out.u8(TTML_SUBTITLING);
        out.bytes(language.getBytes(StandardCharsets.US_ASCII));
        out.u8(purpose << 2);
        out.u8(1);
        out.u8(profile);
        out.u8(text.length);
        out.bytes(text);
        return out.toByteArray();
    }

    /**
     * Returns the language of a DVB TTML subtitling descriptor.
     *
     * @param body the body of the descriptor after its {@code descriptor_tag_extension}, or {@code null}
     * @return the lowercase ISO 639-2 code, or {@code null} when the descriptor is absent or its code is not three
     * letters
     */
    public static String ttmlLanguage(byte[] body) {
        if (body == null || body.length < 3) {
            return null;
        }
        for (var index = 0; index < 3; index++) {
            var c = body[index] & 0xFF;
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z')) {
                return null;
            }
        }
        return new String(body, 0, 3, StandardCharsets.US_ASCII).toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Returns the dispositions the {@code subtitle_purpose} of a DVB TTML subtitling descriptor names (ETSI EN 303 560
     * Table 2): {@link TrackDisposition#HEARING_IMPAIRED} for the hard-of-hearing purposes {@code 0x10} to
     * {@code 0x12}, {@link TrackDisposition#DESCRIPTIONS} for audio-description ({@code 0x30}) and
     * {@link TrackDisposition#COMMENTARY} for content-related-commentary ({@code 0x31}).
     *
     * @param body the body of the descriptor after its {@code descriptor_tag_extension}, or {@code null}
     * @return the dispositions, empty for the dialogue purposes, a reserved value or no descriptor
     */
    public static Set<TrackDisposition> ttmlDispositions(byte[] body) {
        if (body == null || body.length < 4) {
            return Set.of();
        }
        return switch ((body[3] & 0xFF) >>> 2) {
            case 0x10, 0x11, 0x12 -> Set.of(TrackDisposition.HEARING_IMPAIRED);
            case 0x30 -> Set.of(TrackDisposition.DESCRIPTIONS);
            case 0x31 -> Set.of(TrackDisposition.COMMENTARY);
            default -> Set.of();
        };
    }

    /**
     * Returns the service text of a DVB TTML subtitling descriptor, after its profiles, qualifier and essential
     * fonts.
     *
     * @param body the body of the descriptor after its {@code descriptor_tag_extension}, or {@code null}
     * @return the decoded text, or {@code null} when the descriptor is absent, truncated or its text is empty
     */
    public static String ttmlServiceName(byte[] body) {
        if (body == null || body.length < 5) {
            return null;
        }
        var flags = body[4] & 0xFF;
        var position = 5 + (flags & 0x0F) + ((flags & 0x40) != 0 ? 4 : 0);
        if ((flags & 0x80) != 0) {
            if (position >= body.length) {
                return null;
            }
            position += 1 + (body[position] & 0xFF);
        }
        if (position >= body.length) {
            return null;
        }
        var length = body[position] & 0xFF;
        if (length == 0 || position + 1 + length > body.length) {
            return null;
        }
        return dvbString(body, position + 1, length);
    }

    /**
     * Returns whether a language can fill an ISO 639 language descriptor.
     *
     * @param language the language code
     * @return {@code true} for three ASCII characters
     */
    public static boolean isLanguageCode(String language) {
        return language.length() == 3 && language.chars().allMatch(c -> c > 0x20 && c < 0x7F);
    }

    /**
     * Decodes the first string of an ATSC multiple string structure (ATSC A/65 clause 6.10): the
     * segments without compression, in ISO-8859-1 (mode {@code 0x00}) or UTF-16 (mode {@code 0x3F}).
     *
     * @param data the bytes
     * @param offset the index of the structure
     * @param length the length of the structure
     * @return the string, or {@code null} when the structure holds none or it is malformed
     */
    public static String multipleString(byte[] data, int offset, int length) {
        var end = offset + length;
        if (length < 1 || (data[offset] & 0xFF) == 0 || offset + 5 > end) {
            return null;
        }
        var segments = data[offset + 4] & 0xFF;
        var position = offset + 5;
        var text = new StringBuilder();
        for (var segment = 0; segment < segments; segment++) {
            if (position + 3 > end) {
                return null;
            }
            var compression = data[position] & 0xFF;
            var mode = data[position + 1] & 0xFF;
            var count = data[position + 2] & 0xFF;
            position += 3;
            if (position + count > end) {
                return null;
            }
            if (compression == 0 && mode == 0x00) {
                text.append(new String(data, position, count, StandardCharsets.ISO_8859_1));
            } else if (compression == 0 && mode == 0x3F) {
                text.append(new String(data, position, count & ~1, StandardCharsets.UTF_16BE));
            }
            position += count;
        }
        var result = text.toString().strip();
        return result.isEmpty() ? null : result;
    }

    /**
     * Encodes an ATSC component name descriptor (ATSC A/65 clause 6.9.7) of one string in one segment,
     * ISO-8859-1 (mode {@code 0x00}) when the name holds only such characters, UTF-16 (mode {@code 0x3F})
     * otherwise, cut to the 247 bytes a segment of the descriptor holds.
     *
     * @param language the ISO 639-2 language of the string, three ASCII characters
     * @param name the track name
     * @return the descriptor
     */
    public static byte[] componentName(String language, String name) {
        var latin = StandardCharsets.ISO_8859_1.newEncoder().canEncode(name);
        var limit = latin ? MAX_NAME_BYTES : MAX_NAME_BYTES / 2;
        var end = Math.min(name.length(), limit);
        if (end < name.length() && Character.isHighSurrogate(name.charAt(end - 1))) {
            end--;
        }
        var bytes = name.substring(0, end).getBytes(latin ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_16BE);
        var out = new ByteWriter(bytes.length + 10);
        out.u8(COMPONENT_NAME);
        out.u8(8 + bytes.length);
        out.u8(1);
        out.bytes(language.getBytes(StandardCharsets.US_ASCII));
        out.u8(1);
        out.u8(0);
        out.u8(latin ? 0x00 : 0x3F);
        out.u8(bytes.length);
        out.bytes(bytes);
        return out.toByteArray();
    }

    /**
     * Describes the service descriptor of a service.
     *
     * @param type the {@code service_type}
     * @param provider the {@code service_provider_name}, empty when the descriptor names none
     * @param name the {@code service_name}, empty when the descriptor names none
     */
    public record Service(int type, String provider, String name) {
    }

    /**
     * Finds the service descriptor of a service in a service description section (ETSI EN 300 468 clause 5.2.3).
     *
     * @param section the whole section, its {@code CRC_32} included
     * @param serviceId the {@code service_id}, the {@code program_number} of the program
     * @return the first service descriptor of the service, or {@code null} when the section is not a valid service
     * description section of the actual transport stream or does not describe the service with one
     */
    public static Service sdtService(byte[] section, int serviceId) {
        if (!isSdt(section)) {
            return null;
        }
        var end = section.length - 4;
        var position = 11;
        while (position + 5 <= end) {
            var id = (section[position] & 0xFF) << 8 | (section[position + 1] & 0xFF);
            var length = (section[position + 3] & 0x0F) << 8 | (section[position + 4] & 0xFF);
            var loop = position + 5;
            if (loop + length > end) {
                return null;
            }
            if (id == serviceId) {
                for (var at = loop; at + 2 <= loop + length; ) {
                    var tag = section[at] & 0xFF;
                    var size = section[at + 1] & 0xFF;
                    if (at + 2 + size > loop + length) {
                        break;
                    }
                    if (tag == SERVICE && size >= 3) {
                        return service(section, at + 2, size);
                    }
                    at += 2 + size;
                }
                return null;
            }
            position = loop + length;
        }
        return null;
    }

    /**
     * Returns whether a section is a valid service description section of the actual transport stream: table
     * {@code 0x42}, its length matching the bytes, current, its {@code CRC_32} correct.
     *
     * @param section the whole section
     * @return {@code true} for such a section
     */
    public static boolean isSdt(byte[] section) {
        return section.length >= 15 && (section[0] & 0xFF) == SDT_TABLE && (section[1] & 0x80) != 0
                && 3 + ((section[1] & 0x0F) << 8 | (section[2] & 0xFF)) == section.length && (section[5] & 0x01) != 0
                && Crc32Mpeg.update(Crc32Mpeg.MPEG_INIT, section, 0, section.length) == 0;
    }

    /**
     * Decodes the body of a service descriptor.
     *
     * @param data the bytes
     * @param offset the index of the body
     * @param size the length of the body, at least 3
     * @return the service, its strings cut where the body ends
     */
    private static Service service(byte[] data, int offset, int size) {
        var end = offset + size;
        var type = data[offset] & 0xFF;
        var providerLength = Math.min(data[offset + 1] & 0xFF, end - offset - 2);
        var provider = dvbString(data, offset + 2, providerLength);
        var at = offset + 2 + providerLength;
        var name = "";
        if (at < end) {
            var nameLength = Math.min(data[at] & 0xFF, end - at - 1);
            name = dvbString(data, at + 1, nameLength);
        }
        return new Service(type, provider, name);
    }

    /**
     * Encodes a service descriptor (ETSI EN 300 468 clause 6.2.33).
     *
     * @param type the {@code service_type}
     * @param provider the {@code service_provider_name}, empty for none
     * @param name the {@code service_name}, empty for none
     * @return the descriptor, tag and length included
     * @throws MediaException.CapacityExceeded if the two strings take more than the 252 bytes the descriptor holds
     */
    public static byte[] serviceDescriptor(int type, String provider, String name)
            throws MediaException.CapacityExceeded {
        var providerBytes = dvbText(provider);
        var nameBytes = dvbText(name);
        var length = 3 + providerBytes.length + nameBytes.length;
        if (length > 255) {
            throw new MediaException.CapacityExceeded("a service provider and name of " + (length - 3)
                    + " bytes exceed the 252 a DVB service descriptor holds");
        }
        var out = new ByteWriter(2 + length);
        out.u8(SERVICE);
        out.u8(length);
        out.u8(type);
        out.u8(providerBytes.length);
        out.bytes(providerBytes);
        out.u8(nameBytes.length);
        out.bytes(nameBytes);
        return out.toByteArray();
    }

    /**
     * Encodes a service description section of the actual transport stream that lists services with their service
     * descriptors, each running, without EIT and not scrambled.
     *
     * @param transportStreamId the {@code transport_stream_id}
     * @param originalNetworkId the {@code original_network_id}
     * @param services the {@code service_id} of each service, the {@code program_number} of its program
     * @param descriptors the service descriptor of each service, in the same order
     * @return the whole section, its {@code CRC_32} included
     * @throws MediaException.CapacityExceeded if the section exceeds the 1021 bytes a section length allows
     */
    public static byte[] sdt(int transportStreamId, int originalNetworkId, int[] services, byte[][] descriptors)
            throws MediaException.CapacityExceeded {
        var body = new ByteWriter(64);
        body.u16be(transportStreamId);
        body.u8(0xC1);
        body.u8(0);
        body.u8(0);
        body.u16be(originalNetworkId);
        body.u8(0xFF);
        for (var index = 0; index < services.length; index++) {
            body.u16be(services[index]);
            body.u8(0xFC);
            body.u16be(RUNNING << 13 | descriptors[index].length);
            body.bytes(descriptors[index]);
        }
        return section(SDT_TABLE, body.toByteArray());
    }

    /**
     * Rebuilds a service description section with a new service descriptor for one service: the first service
     * descriptor of the service is replaced (its {@code service_type} kept), or the descriptor added to the service's
     * loop when it has none, or the service added, running, when the section does not list it.
     *
     * @param section the whole section, valid as {@link #isSdt(byte[])} checks
     * @param serviceId the {@code service_id}
     * @param type the {@code service_type} of a descriptor that is added
     * @param provider the new {@code service_provider_name}, empty for none
     * @param name the new {@code service_name}, empty for none
     * @return the rebuilt section, its {@code CRC_32} included
     * @throws MediaException.CapacityExceeded if the strings outgrow the descriptor or the section its length field
     */
    public static byte[] rebuildSdt(byte[] section, int serviceId, int type, String provider, String name)
            throws MediaException.CapacityExceeded {
        var end = section.length - 4;
        var out = new ByteWriter(section.length + 256);
        out.bytes(section, 3, 8);
        var position = 11;
        var found = false;
        while (position + 5 <= end) {
            var id = (section[position] & 0xFF) << 8 | (section[position + 1] & 0xFF);
            var length = (section[position + 3] & 0x0F) << 8 | (section[position + 4] & 0xFF);
            var loop = position + 5;
            if (loop + length > end) {
                break;
            }
            var descriptors = Arrays.copyOfRange(section, loop, loop + length);
            if (id == serviceId && !found) {
                found = true;
                descriptors = replaceService(descriptors, type, provider, name);
                if (descriptors.length > 0xFFF) {
                    throw new MediaException.CapacityExceeded("the descriptors of service " + serviceId
                            + " exceed the 4095 bytes their length field holds");
                }
            }
            out.bytes(section, position, 3);
            out.u16be((section[position + 3] & 0xF0) << 8 | descriptors.length);
            out.bytes(descriptors);
            position = loop + length;
        }
        if (!found) {
            var descriptor = serviceDescriptor(type, provider, name);
            out.u16be(serviceId);
            out.u8(0xFC);
            out.u16be(RUNNING << 13 | descriptor.length);
            out.bytes(descriptor);
        }
        return section(section[0] & 0xFF, out.toByteArray());
    }

    /**
     * Replaces the first service descriptor of a descriptor loop, keeping its {@code service_type}, or appends one.
     *
     * @param descriptors the loop
     * @param type the {@code service_type} of an appended descriptor
     * @param provider the new provider
     * @param name the new name
     * @return the new loop
     */
    private static byte[] replaceService(byte[] descriptors, int type, String provider, String name)
            throws MediaException.CapacityExceeded {
        var out = new ByteWriter(descriptors.length + 64);
        var replaced = false;
        var position = 0;
        while (position + 2 <= descriptors.length) {
            var tag = descriptors[position] & 0xFF;
            var size = descriptors[position + 1] & 0xFF;
            if (position + 2 + size > descriptors.length) {
                break;
            }
            if (tag == SERVICE && size >= 1 && !replaced) {
                replaced = true;
                out.bytes(serviceDescriptor(descriptors[position + 2] & 0xFF, provider, name));
            } else {
                out.bytes(descriptors, position, 2 + size);
            }
            position += 2 + size;
        }
        out.bytes(descriptors, position, descriptors.length - position);
        if (!replaced) {
            out.bytes(serviceDescriptor(type, provider, name));
        }
        return out.toByteArray();
    }

    /**
     * Frames a long-form section of the DVB tables: the {@code table_id}, the section syntax indicator and the
     * reserved bits, the {@code section_length}, the body and the {@code CRC_32}.
     *
     * @param table the {@code table_id}
     * @param body the section after its {@code section_length} field, CRC excluded
     * @return the whole section
     * @throws MediaException.CapacityExceeded if the section exceeds the 1021 bytes a section length allows
     */
    private static byte[] section(int table, byte[] body) throws MediaException.CapacityExceeded {
        var length = body.length + 4;
        if (length > MAX_SDT_SECTION_LENGTH) {
            throw new MediaException.CapacityExceeded("a service description section of " + length
                    + " bytes exceeds the " + MAX_SDT_SECTION_LENGTH + " a section length allows");
        }
        var section = new byte[3 + length];
        section[0] = (byte) table;
        section[1] = (byte) (0xF0 | length >> 8);
        section[2] = (byte) length;
        System.arraycopy(body, 0, section, 3, body.length);
        var crc = Crc32Mpeg.update(Crc32Mpeg.MPEG_INIT, section, 0, section.length - 4);
        section[section.length - 4] = (byte) (crc >>> 24);
        section[section.length - 3] = (byte) (crc >>> 16);
        section[section.length - 2] = (byte) (crc >>> 8);
        section[section.length - 1] = (byte) crc;
        return section;
    }

    /**
     * Decodes a DVB text string (ETSI EN 300 468 Annex A): without a leading selection byte the default table, read
     * here as ISO/IEC 6937 (its non-spacing diacritical marks composed with the letter that follows them, its
     * printable ASCII range as ASCII); after one, ISO/IEC 8859-5 to 8859-15 ({@code 0x01} to {@code 0x0B}, or
     * {@code 0x10} with the part number), UCS-2 ({@code 0x11}), KS X 1001 ({@code 0x12}), GB 2312 ({@code 0x13}),
     * Big5 ({@code 0x14}) or UTF-8 ({@code 0x15}). The emphasis control codes are dropped and the line break control
     * code becomes a line feed.
     *
     * @param data the bytes
     * @param offset the index of the string
     * @param length its length
     * @return the text, empty for an empty string
     */
    public static String dvbString(byte[] data, int offset, int length) {
        if (length <= 0) {
            return "";
        }
        var first = data[offset] & 0xFF;
        if (first >= 0x20) {
            return iso6937(data, offset, length);
        }
        var start = offset + 1;
        var end = offset + length;
        Charset charset = null;
        switch (first) {
            case 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x09, 0x0A, 0x0B -> charset = latin(first + 4);
            case 0x10 -> {
                if (length >= 3) {
                    charset = latin(data[offset + 2] & 0xFF);
                }
                start = offset + 3;
            }
            case 0x11 -> charset = StandardCharsets.UTF_16BE;
            case 0x12 -> charset = optional("EUC-KR");
            case 0x13 -> charset = optional("GB2312");
            case 0x14 -> charset = optional("Big5");
            case 0x15 -> charset = StandardCharsets.UTF_8;
            case 0x1F -> start = offset + 2;
            default -> {
            }
        }
        if (start >= end) {
            return "";
        }
        if (charset == null) {
            return iso6937(data, start, end - start);
        }
        var wide = charset == StandardCharsets.UTF_16BE || charset == StandardCharsets.UTF_8;
        var text = new String(data, start, end - start, charset);
        var out = new StringBuilder(text.length());
        for (var index = 0; index < text.length(); index++) {
            var character = text.charAt(index);
            var control = wide ? character >= 0xE080 && character <= 0xE09F : character >= 0x80 && character <= 0x9F;
            if (!control) {
                out.append(character);
            } else if ((character & 0xFF) == 0x8A) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    /**
     * Decodes a string of the ISO/IEC 6937 default table, its control codes handled as {@link #dvbString} describes.
     *
     * @param data the bytes
     * @param offset the index of the string
     * @param length its length
     * @return the text, composed to NFC
     */
    private static String iso6937(byte[] data, int offset, int length) {
        var out = new StringBuilder(length);
        var mark = '￿';
        for (var index = offset; index < offset + length; index++) {
            var value = data[index] & 0xFF;
            char character;
            if (value < 0x20) {
                continue;
            } else if (value < 0x7F) {
                character = (char) value;
            } else if (value < 0xA0) {
                if (value == 0x8A) {
                    out.append('\n');
                }
                continue;
            } else if (value >= 0xC0 && value <= 0xCF) {
                mark = ISO6937_DIACRITICS.charAt(value - 0xC0);
                continue;
            } else {
                character = ISO6937_HIGH.charAt(value - 0xA0);
                if (character == '￿') {
                    mark = '￿';
                    continue;
                }
            }
            out.append(character);
            if (mark != '￿') {
                out.append(mark);
                mark = '￿';
            }
        }
        return Normalizer.normalize(out, Normalizer.Form.NFC);
    }

    /**
     * Encodes a DVB text string: as the bytes themselves when every character is printable ASCII other than
     * {@code $} (which ISO/IEC 6937 replaces with the currency sign), else as UTF-8 after the selection byte
     * {@code 0x15}.
     *
     * @param text the string to encode
     * @return the bytes
     */
    public static byte[] dvbText(String text) {
        var plain = text.chars().allMatch(c -> c >= 0x20 && c < 0x7F && c != '$');
        if (plain) {
            return text.getBytes(StandardCharsets.US_ASCII);
        }
        var utf8 = text.getBytes(StandardCharsets.UTF_8);
        var bytes = new byte[1 + utf8.length];
        bytes[0] = 0x15;
        System.arraycopy(utf8, 0, bytes, 1, utf8.length);
        return bytes;
    }

    /**
     * Returns an ISO/IEC 8859 part.
     *
     * @param part the part number
     * @return the charset, or {@code null} when the platform lacks it
     */
    private static Charset latin(int part) {
        return optional(part == 11 ? "x-iso-8859-11" : "ISO-8859-" + part);
    }

    /**
     * Returns a charset by name.
     *
     * @param name the charset name
     * @return the charset, or {@code null} when the platform lacks it
     */
    private static Charset optional(String name) {
        try {
            return Charset.isSupported(name) ? Charset.forName(name) : null;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
