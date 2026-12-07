/* Reference harness of SilkDecoderGoldenTest: decodes the SILK-only packets of an opus_demo stream with silk_Decode
   the way SilkReferenceDriver does, and writes the interleaved int16 output.

   silkdec <in.bit> <out.pcm> <api rate> <api channels> <loss period> <fec 0|1>

   The packet framing (codes 0 to 3), the 10 ms minimum payload, the silence before the first packet, the DTX frames
   (one byte or less) concealed for the frame duration and the loss rule (packet i lost when i % period ==
   period - 1; with fec, the next packet's LBRR data rebuilds its last frame duration and the rest is concealed) are
   those of SilkReferenceDriver. Prints the number of decoded packets whose final range differs from the stream's. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "opus.h"
#include "API.h"
#include "entdec.h"
#include "arch.h"
#include "float_cast.h"

typedef struct {
    unsigned char *data;
    int len;
    opus_uint32 rng;
} Packet;

static void *dec_state;
static silk_DecControlStruct control;
static int api_rate, api_channels, any_decoded;
static FILE *out;

static unsigned rd32(const unsigned char *b) {
    return ((unsigned) b[0] << 24) | ((unsigned) b[1] << 16) | ((unsigned) b[2] << 8) | b[3];
}

static int frames(const unsigned char *p, int plen, int offs[48], int lens[48]) {
    const unsigned char *frame_ptrs[48];
    opus_int16 sizes[48];
    unsigned char toc;
    int n = opus_packet_parse(p, plen, &toc, frame_ptrs, sizes, NULL), i;
    for (i = 0; i < n; i++) {
        offs[i] = (int) (frame_ptrs[i] - p);
        lens[i] = sizes[i];
    }
    return n;
}

static int toc_samples(const unsigned char *p) {
    static const int ms[4] = {10, 20, 40, 60};
    return api_rate * ms[(p[0] >> 3) & 3] / 1000;
}

static int bw_rate(int config) {
    return config < 4 ? 8000 : config < 8 ? 12000 : 16000;
}

static int decode_frame(const unsigned char *data, int len, int audiosize, int lost_flag, int stream_channels,
                        int internal_rate, opus_uint32 *rng_out) {
    static opus_int16 pcm[48000 * 2];
#ifdef RES2INT16
    static opus_res res[48000 * 2];
#endif
    ec_dec dec;
    int decoded = 0, p = 0, i;
    if (data == NULL && !any_decoded) {
        memset(pcm, 0, (size_t) audiosize * api_channels * sizeof(opus_int16));
        fwrite(pcm, sizeof(opus_int16), audiosize * api_channels, out);
        return audiosize;
    }
    if (data != NULL) any_decoded = 1;
    control.payloadSize_ms = 1000 * audiosize / api_rate > 10 ? 1000 * audiosize / api_rate : 10;
    if (data != NULL) {
        control.nChannelsInternal = stream_channels;
        control.internalSampleRate = internal_rate;
        ec_dec_init(&dec, (unsigned char *) data, len);
    } else {
        ec_dec_init(&dec, NULL, 0);
    }
    do {
        opus_int32 n;
#ifdef RES2INT16
        int r = silk_Decode(dec_state, &control, lost_flag, decoded == 0, &dec, res + p, &n, 0);
        for (i = 0; i < n * api_channels; i++) pcm[p + i] = RES2INT16(res[p + i]);
#else
        int r = silk_Decode(dec_state, &control, lost_flag, decoded == 0, &dec, pcm + p, &n, 0);
#endif
        if (r != 0) {
            if (lost_flag != 0) {
                n = audiosize;
                memset(pcm + p, 0, (size_t) audiosize * api_channels * sizeof(opus_int16));
            } else {
                fprintf(stderr, "silk error %d\n", r);
                exit(1);
            }
        }
        p += n * api_channels;
        decoded += n;
    } while (decoded < audiosize);
    if (rng_out != NULL) *rng_out = dec.rng;
    fwrite(pcm, sizeof(opus_int16), decoded * api_channels, out);
    (void) i;
    return decoded;
}

static void plc(int duration) {
    int f20 = api_rate / 50;
    while (duration > 0) {
        int chunk = duration < f20 ? duration : f20;
        decode_frame(NULL, 0, chunk, 1, 0, 0, NULL);
        duration -= chunk;
    }
}

int main(int argc, char **argv) {
    FILE *in;
    Packet *packets = NULL;
    int count = 0, cap = 0, i, size, loss_period, fec, mismatches = 0;
    unsigned char hdr[8];
    if (argc != 7) {
        fprintf(stderr, "usage: silkdec in.bit out.pcm rate channels loss_period fec\n");
        return 2;
    }
    in = fopen(argv[1], "rb");
    while (fread(hdr, 1, 8, in) == 8) {
        int len = (int) rd32(hdr);
        if (count == cap) {
            cap = cap ? 2 * cap : 256;
            packets = realloc(packets, cap * sizeof(Packet));
        }
        packets[count].data = malloc(len > 0 ? len : 1);
        if (fread(packets[count].data, 1, len, in) != (size_t) len) break;
        packets[count].len = len;
        packets[count].rng = rd32(hdr + 4);
        count++;
    }
    fclose(in);
    out = fopen(argv[2], "wb");
    api_rate = atoi(argv[3]);
    api_channels = atoi(argv[4]);
    loss_period = atoi(argv[5]);
    fec = atoi(argv[6]);
    silk_Get_Decoder_Size(&size);
    dec_state = malloc(size);
    silk_InitDecoder(dec_state);
    control.nChannelsAPI = api_channels;
    control.API_sampleRate = api_rate;
    for (i = 0; i < count; i++) {
        int lost = loss_period > 0 && i % loss_period == loss_period - 1;
        int offs[48], lens[48], n, f;
        if (!lost) {
            const unsigned char *p = packets[i].data;
            int fsz = toc_samples(p), dtx = 0;
            opus_uint32 rng = 0;
            n = frames(p, packets[i].len, offs, lens);
            for (f = 0; f < n; f++) {
                if (lens[f] <= 1) {
                    plc(fsz);
                    dtx = 1;
                } else {
                    decode_frame(p + offs[f], lens[f], fsz, 0, (p[0] >> 2) & 1 ? 2 : 1, bw_rate(p[0] >> 3), &rng);
                }
            }
            if (!dtx && rng != packets[i].rng) mismatches++;
            continue;
        }
        n = frames(packets[i].data, packets[i].len, offs, lens);
        {
            int dur = n * toc_samples(packets[i].data);
            if (fec && i + 1 < count && packets[i + 1].len > 1) {
                const unsigned char *nx = packets[i + 1].data;
                int pfs = toc_samples(nx);
                frames(nx, packets[i + 1].len, offs, lens);
                if (dur > pfs) plc(dur - pfs);
                if (lens[0] > 1) {
                    decode_frame(nx + offs[0], lens[0], pfs, 2, (nx[0] >> 2) & 1 ? 2 : 1, bw_rate(nx[0] >> 3), NULL);
                } else {
                    plc(pfs);
                }
            } else {
                plc(dur);
            }
        }
    }
    fclose(out);
    printf("%d\n", mismatches);
    return 0;
}
