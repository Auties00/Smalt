/* Reference harness of OpusCallGoldenTest: encodes 16 kHz mono s16le PCM in the voice-call configuration (VOIP,
   25 kb/s VBR, complexity 9, in-band FEC at the given loss rate, DTX, voice signal, 16-bit depth, wideband cap,
   60 ms frames) with opus_encode_float, padding with silence until the coded length reaches the input length plus
   the look-ahead, and writes the packets in opus_demo form (length BE32, final range BE32, payload). It then
   decodes them at 16 kHz with opus_decode_float, rebuilding packet i from the next packet's FEC when i % 5 == 3
   and concealing it when i % 7 == 5, and writes the float output (little endian).

   call <in.pcm> <loss %> <out.bit> <out.f32> */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "opus.h"

static void be32(FILE *f, unsigned v) {
    unsigned char b[4] = {(unsigned char)(v >> 24), (unsigned char)(v >> 16), (unsigned char)(v >> 8), (unsigned char)v};
    fwrite(b, 1, 4, f);
}

int main(int argc, char **argv) {
    FILE *in, *bit, *dec_out;
    long bytes, total, coded = 0, position = 0, target;
    short *pcm;
    int err, frame = 960, count = 0, i;
    opus_int32 lookahead;
    unsigned char **packets;
    int *lens;
    float buffer[960], out[2 * 960];
    OpusEncoder *enc;
    OpusDecoder *dec;
    if (argc != 5) {
        fprintf(stderr, "usage: call in.pcm loss out.bit out.f32\n");
        return 2;
    }
    in = fopen(argv[1], "rb");
    fseek(in, 0, SEEK_END);
    bytes = ftell(in);
    fseek(in, 0, SEEK_SET);
    pcm = malloc(bytes);
    fread(pcm, 1, bytes, in);
    fclose(in);
    total = bytes / 2;
    enc = opus_encoder_create(16000, 1, OPUS_APPLICATION_VOIP, &err);
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(25000));
    opus_encoder_ctl(enc, OPUS_SET_VBR(1));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(9));
    opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(1));
    opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(atoi(argv[2])));
    opus_encoder_ctl(enc, OPUS_SET_DTX(1));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    opus_encoder_ctl(enc, OPUS_SET_LSB_DEPTH(16));
    opus_encoder_ctl(enc, OPUS_SET_MAX_BANDWIDTH(OPUS_BANDWIDTH_WIDEBAND));
    opus_encoder_ctl(enc, OPUS_GET_LOOKAHEAD(&lookahead));
    target = total + lookahead;
    packets = malloc(sizeof(*packets) * (target / frame + 2));
    lens = malloc(sizeof(*lens) * (target / frame + 2));
    bit = fopen(argv[3], "wb");
    while (coded < target) {
        opus_uint32 rng;
        for (i = 0; i < frame; i++) {
            long sample = position + i;
            buffer[i] = sample < total ? (1.0f / 32768) * pcm[sample] : 0;
        }
        position += frame;
        packets[count] = malloc(1500);
        lens[count] = opus_encode_float(enc, buffer, frame, packets[count], 1500);
        if (lens[count] <= 0) {
            fprintf(stderr, "encode failed: %d\n", lens[count]);
            return 1;
        }
        opus_encoder_ctl(enc, OPUS_GET_FINAL_RANGE(&rng));
        be32(bit, (unsigned) lens[count]);
        be32(bit, rng);
        fwrite(packets[count], 1, lens[count], bit);
        coded += frame;
        count++;
    }
    fclose(bit);
    dec = opus_decoder_create(16000, 1, &err);
    dec_out = fopen(argv[4], "wb");
    for (i = 0; i < count; i++) {
        int samples;
        if (i % 5 == 3 && i + 1 < count) {
            samples = opus_decode_float(dec, packets[i + 1], lens[i + 1], out, frame, 1);
        } else if (i % 7 == 5) {
            samples = opus_decode_float(dec, NULL, 0, out, frame, 0);
        } else {
            samples = opus_decode_float(dec, packets[i], lens[i], out, frame, 0);
        }
        if (samples <= 0) {
            fprintf(stderr, "decode failed at packet %d: %d\n", i, samples);
            return 1;
        }
        fwrite(out, sizeof(float), samples, dec_out);
    }
    fclose(dec_out);
    return 0;
}
