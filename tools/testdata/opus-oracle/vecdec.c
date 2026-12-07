/* Reference harness of OpusDecoderGoldenTest: decodes an opus_demo bitstream like OpusConformanceTest.decode, with
   opus_decode (soft clip, 16-bit) at the given rate and channels; with "lossy" 1 the packets at index 3, 10, 17, ...
   are concealed with opus_decode(NULL) at the last packet duration; trailing lost packets are dropped.

   vecdec <in.bit> <rate> <channels> <lossy 0|1> <out.pcm> */
#include <stdio.h>
#include <stdlib.h>
#include "opus.h"

static unsigned be32(const unsigned char *b) {
    return ((unsigned) b[0] << 24) | ((unsigned) b[1] << 16) | ((unsigned) b[2] << 8) | b[3];
}

int main(int argc, char **argv) {
    FILE *in = fopen(argv[1], "rb");
    int rate = atoi(argv[2]), channels = atoi(argv[3]), lossy = atoi(argv[4]);
    FILE *out = fopen(argv[5], "wb");
    static unsigned char *data[100000];
    static int lens[100000];
    int n = 0, err, i, end;
    unsigned char hdr[8];
    static opus_int16 pcm[48000 * 2 * 2];
    OpusDecoder *dec = opus_decoder_create(rate, channels, &err);
    while (fread(hdr, 1, 8, in) == 8) {
        int len = (int) be32(hdr);
        data[n] = malloc(len > 0 ? len : 1);
        if (fread(data[n], 1, len, in) != (size_t) len) break;
        lens[n] = len;
        if (lossy && n % 7 == 3) lens[n] = 0;
        n++;
    }
    end = n;
    while (end > 0 && lens[end - 1] == 0) end--;
    for (i = 0; i < end; i++) {
        int samples;
        if (lens[i] == 0) {
            opus_int32 dur;
            opus_decoder_ctl(dec, OPUS_GET_LAST_PACKET_DURATION(&dur));
            samples = opus_decode(dec, NULL, 0, pcm, dur, 0);
        } else {
            samples = opus_decode(dec, data[i], lens[i], pcm, 48000 * 2, 0);
        }
        if (samples < 0) { fprintf(stderr, "packet %d: %d\n", i, samples); return 1; }
        fwrite(pcm, 2, samples * channels, out);
    }
    fclose(out);
    return 0;
}
