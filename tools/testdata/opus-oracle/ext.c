/* Reference harness of OpusExtensionsGoldenTest: drives the padding extensions of libopus (src/extensions.c,
   src/repacketizer.c) directly.

   ext <cases>
       For each case c from 0 to cases - 1, seeds the xorshift32 generator below with c + 1 and draws a frame count
       and a list of extensions in frame order: random ones, ones that repeat a template in every frame (the shape
       the "Repeat These Extensions" indicator codes), or both. It then
         - writes them with opus_packet_extensions_generate (no padding, then padded by 0 to 19 bytes),
         - lists the padded area with opus_packet_extensions_parse and counts it with opus_packet_extensions_count,
         - flips 0 to 2 random bytes of the area and walks it with opus_extension_iterator_next,
         - builds a packet of that many CELT 2.5 ms frames of random bytes carrying the area and merges it with a
           second packet of 1 to 4 frames and its own extensions through the repacketizer (opus_repacketizer_cat,
           opus_repacketizer_out),
       and prints one line: c, the frame count, the extension count, the generated length, the FNV-1a hash of the
       padded area, the parse result and the hash of its list, the count, the iterator's last result, the number
       of extensions it returned and the hash of their list, the merge result and the hash of the merged packet.
       A list hashes each extension as its id, frame, payload offset and payload length (32-bit little endian). */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "opus.h"
#include "opus_private.h"

static unsigned state;

static unsigned next(void) {
    state ^= state << 13;
    state ^= state >> 17;
    state ^= state << 5;
    return state;
}

static unsigned below(unsigned n) {
    return next() % n;
}

typedef struct {
    unsigned long long h;
} Fnv;

static void fnv_bytes(Fnv *f, const unsigned char *data, int len) {
    int i;
    for (i = 0; i < len; i++) {
        f->h ^= data[i];
        f->h *= 0x100000001b3ULL;
    }
}

static void fnv_int(Fnv *f, int v) {
    unsigned char b[4] = {(unsigned char)v, (unsigned char)(v >> 8), (unsigned char)(v >> 16),
                          (unsigned char)(v >> 24)};
    fnv_bytes(f, b, 4);
}

static void fnv_ext(Fnv *f, const opus_extension_data *ext, const unsigned char *base) {
    fnv_int(f, ext->id);
    fnv_int(f, ext->frame);
    fnv_int(f, (int)(ext->data - base));
    fnv_int(f, ext->len);
}

#define MAX_EXT 400

static unsigned char payloads[2 * MAX_EXT][700];

/* Draws one extension of an id, with a length drawn for it unless given (>= 0). */
static void draw(opus_extension_data *ext, int slot, int id, int frame, int len) {
    int i;
    if (len < 0) len = id < 32 ? (int)below(2) : (int)below(below(4) == 0 ? 700 : 40);
    for (i = 0; i < len; i++) payloads[slot][i] = (unsigned char)next();
    ext->id = id;
    ext->frame = frame;
    ext->data = payloads[slot];
    ext->len = len;
}

static int random_id(void) {
    return below(2) ? 3 + (int)below(29) : 32 + (int)below(96);
}

/* Draws the extensions of nb_frames frames in frame order; returns their count. */
static int draw_list(opus_extension_data *exts, int nb_frames, int slot0) {
    int mode = (int)below(3);
    int n = 0;
    int f, i;
    if (mode == 0) {
        int count = (int)below(12);
        int frames[12];
        for (i = 0; i < count; i++) frames[i] = (int)below(nb_frames);
        /* insertion sort: frame order */
        for (i = 1; i < count; i++) {
            int v = frames[i], j = i;
            while (j > 0 && frames[j - 1] > v) { frames[j] = frames[j - 1]; j--; }
            frames[j] = v;
        }
        for (i = 0; i < count; i++) {
            draw(&exts[n], slot0 + n, random_id(), frames[i], -1);
            n++;
        }
    } else {
        int k = 1 + (int)below(4);
        int ids[4], lens[4];
        int extra_every = mode == 2 ? 2 + (int)below(4) : 0;
        int skip_from = below(4) == 0 ? (int)below(nb_frames) : nb_frames;
        for (i = 0; i < k; i++) {
            ids[i] = random_id();
            lens[i] = ids[i] < 32 ? (int)below(2) : -1;
        }
        for (f = 0; f < nb_frames && n + k + 1 < MAX_EXT; f++) {
            int kept = f >= skip_from ? (int)below(k + 1) : k;
            for (i = 0; i < kept; i++) {
                draw(&exts[n], slot0 + n, ids[i], f, lens[i]);
                n++;
            }
            if (extra_every && f % extra_every == 0) {
                draw(&exts[n], slot0 + n, random_id(), f, -1);
                n++;
            }
        }
    }
    return n;
}

/* Writes a code 3 packet of nb_frames CELT NB 2.5 ms frames of random bytes (CBR, 1 to 9 bytes each) whose
   padding holds the extension area; returns its length. */
static int build_packet(unsigned char *out, int nb_frames, const unsigned char *area, int area_len) {
    int size = 1 + (int)below(9);
    int pos = 0, i, left;
    out[pos++] = (16 << 3) | 3;
    out[pos++] = (unsigned char)(nb_frames | (area_len > 0 ? 0x40 : 0));
    if (area_len > 0) {
        left = area_len;
        while (left >= 255) {
            out[pos++] = 255;
            left -= 254;
        }
        out[pos++] = (unsigned char)left;
    }
    for (i = 0; i < nb_frames * size; i++) out[pos++] = (unsigned char)next();
    memcpy(out + pos, area, area_len);
    return pos + area_len;
}

int main(int argc, char **argv) {
    static opus_extension_data exts[MAX_EXT], parsed[MAX_EXT], second[MAX_EXT];
    static unsigned char area[1 << 17], area2[1 << 17], mutated[1 << 17], packet1[1 << 18], packet2[1 << 18],
            merged[1 << 19];
    int cases = argc > 1 ? atoi(argv[1]) : 0;
    int c;
    for (c = 0; c < cases; c++) {
        int nb_frames, n, len, padded, parse_ret, count, last, returned, i, flips, n2, frames2, len2, p1, p2,
                merge_ret;
        opus_int32 nb_parsed;
        Fnv area_hash = {0xcbf29ce484222325ULL}, parse_hash = {0xcbf29ce484222325ULL},
            iter_hash = {0xcbf29ce484222325ULL}, merge_hash = {0xcbf29ce484222325ULL};
        OpusExtensionIterator iter;
        opus_extension_data ext;
        OpusRepacketizer rp;
        state = (unsigned)c + 1;
        nb_frames = 1 + (int)below(48);
        n = draw_list(exts, nb_frames, 0);
        len = opus_packet_extensions_generate(NULL, sizeof(area), exts, n, nb_frames, 0);
        padded = len < 0 ? len : len + (int)below(20);
        if (len >= 0) {
            opus_packet_extensions_generate(area, padded, exts, n, nb_frames, 1);
            fnv_bytes(&area_hash, area, padded);
        }
        nb_parsed = MAX_EXT;
        parse_ret = len < 0 ? 0 : opus_packet_extensions_parse(area, padded, parsed, &nb_parsed, nb_frames);
        if (len < 0) nb_parsed = 0;
        fnv_int(&parse_hash, nb_parsed);
        for (i = 0; i < nb_parsed; i++) fnv_ext(&parse_hash, &parsed[i], area);
        count = len < 0 ? 0 : opus_packet_extensions_count(area, padded, nb_frames);
        /* mutation */
        if (len < 0) padded = 0;
        memcpy(mutated, area, padded);
        flips = padded > 0 ? (int)below(3) : 0;
        for (i = 0; i < flips; i++) {
            int at = (int)below(padded);
            mutated[at] = (unsigned char)next();
        }
        opus_extension_iterator_init(&iter, mutated, padded, nb_frames);
        returned = 0;
        while ((last = opus_extension_iterator_next(&iter, &ext)) > 0) {
            fnv_ext(&iter_hash, &ext, mutated);
            returned++;
        }
        /* merge with a second packet */
        frames2 = 1 + (int)below(4);
        n2 = draw_list(second, frames2, MAX_EXT);
        len2 = opus_packet_extensions_generate(area2, sizeof(area2), second, n2, frames2, 0);
        merge_ret = 0;
        if (len >= 0 && len2 >= 0 && nb_frames + frames2 <= 48) {
            p1 = build_packet(packet1, nb_frames, area, padded);
            p2 = build_packet(packet2, frames2, area2, len2);
            opus_repacketizer_init(&rp);
            merge_ret = opus_repacketizer_cat(&rp, packet1, p1);
            if (merge_ret == OPUS_OK) merge_ret = opus_repacketizer_cat(&rp, packet2, p2);
            if (merge_ret == OPUS_OK) merge_ret = opus_repacketizer_out(&rp, merged, sizeof(merged));
            if (merge_ret > 0) fnv_bytes(&merge_hash, merged, merge_ret);
        }
        printf("%d %d %d %d %016llx %d %016llx %d %d %d %016llx %d %016llx\n", c, nb_frames, n, len,
               area_hash.h, parse_ret, parse_hash.h, count, last, returned, iter_hash.h, merge_ret, merge_hash.h);
    }
    return 0;
}
