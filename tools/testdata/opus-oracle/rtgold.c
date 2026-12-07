/* Reference harness of OpusRealtimeGoldenTest: drives the 16-bit entry points of libopus like a voice call.

   rtgold <in.pcm> <frame ms> <schedule 0|1> <loss %> <encoder reset> <decoder reset> <mask %> <seed>
          <out.bit> <out.pcm> <out.state>

   Encodes 16 kHz mono s16le PCM with opus_encode, opened like OpusEncoder with OpusEncoderOptions.forVoip
   (constrained VBR, complexity 9, automatic signal) and then given the call controls (25 kb/s constrained VBR,
   complexity 9, in-band FEC, the loss percentage, DTX, automatic channels, voice, 16-bit depth, wideband cap).
   With the schedule, the bitrate, expected loss, VBR or CBR, complexity and maximum bandwidth are retargeted once a
   second from the tables of OpusRealtimeGoldenTest; the encoder (decoder) is reset before the packet of index
   "encoder reset" ("decoder reset"), -1 for never. The decoder follows the jitter-buffer policy of the test under
   its xorshift64 loss mask. Writes the packets in opus_demo form, the decoded samples and the state record
   (big-endian 32-bit values: OPUS_GET_BITRATE after each retarget; per packet the LBRR flag, the sample count and
   the bandwidth; the look-ahead; per decode call the sample count and OPUS_GET_LAST_PACKET_DURATION). */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "opus.h"

#define RATE 16000

static const int SCHEDULE_BITRATE[10] = {25000, 20000, 32000, 16000, 12000, 8000, 25000, 6000, 32000, 24000};
static const int SCHEDULE_LOSS[10] = {0, 5, 10, 15, 20, 25, 10, 0, 25, 5};
static const int SCHEDULE_VBR[10] = {1, 1, 1, 0, 1, 1, 0, 1, 1, 1};
static const int SCHEDULE_COMPLEXITY[10] = {9, 9, 4, 9, 2, 10, 0, 5, 1, 9};
static const int SCHEDULE_BANDWIDTH[10] = {
    OPUS_BANDWIDTH_WIDEBAND, OPUS_BANDWIDTH_WIDEBAND, OPUS_BANDWIDTH_NARROWBAND, OPUS_BANDWIDTH_WIDEBAND,
    OPUS_BANDWIDTH_MEDIUMBAND, OPUS_BANDWIDTH_WIDEBAND, OPUS_BANDWIDTH_SUPERWIDEBAND, OPUS_BANDWIDTH_WIDEBAND,
    OPUS_BANDWIDTH_FULLBAND, OPUS_BANDWIDTH_WIDEBAND};

static void be32(FILE *f, unsigned v) {
    unsigned char b[4] = {(unsigned char)(v >> 24), (unsigned char)(v >> 16), (unsigned char)(v >> 8), (unsigned char)v};
    fwrite(b, 1, 4, f);
}

static unsigned long long next(unsigned long long *rng) {
    unsigned long long x = *rng;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    *rng = x;
    return x >> 32;
}

static void record(OpusDecoder *dec, int samples, const short *out, FILE *state, FILE *decoded) {
    opus_int32 duration;
    if (samples < 0) {
        fprintf(stderr, "decode failed: %d\n", samples);
        exit(1);
    }
    opus_decoder_ctl(dec, OPUS_GET_LAST_PACKET_DURATION(&duration));
    be32(state, (unsigned) samples);
    be32(state, (unsigned) duration);
    fwrite(out, sizeof(short), samples, decoded);
}

int main(int argc, char **argv) {
    FILE *in, *bit, *decoded, *state;
    long bytes, total, coded = 0, position = 0, target;
    short *pcm, buffer[RATE / 1000 * 60], out[5760];
    int frame_ms, schedule, loss, enc_reset, dec_reset, mask, frame, per_tick, count = 0, cap, err, i;
    long long seed;
    unsigned long long rng;
    unsigned char **packets;
    int *lens, *received;
    opus_int32 lookahead;
    OpusEncoder *enc;
    OpusDecoder *dec;
    if (argc != 12) {
        fprintf(stderr, "usage: rtgold in.pcm frame_ms schedule loss enc_reset dec_reset mask seed out.bit out.pcm "
                        "out.state\n");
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
    frame_ms = atoi(argv[2]);
    schedule = atoi(argv[3]);
    loss = atoi(argv[4]);
    enc_reset = atoi(argv[5]);
    dec_reset = atoi(argv[6]);
    mask = atoi(argv[7]);
    seed = atoll(argv[8]);
    bit = fopen(argv[9], "wb");
    decoded = fopen(argv[10], "wb");
    state = fopen(argv[11], "wb");
    enc = opus_encoder_create(RATE, 1, OPUS_APPLICATION_VOIP, &err);
    opus_encoder_ctl(enc, OPUS_SET_VBR(1));
    opus_encoder_ctl(enc, OPUS_SET_VBR_CONSTRAINT(1));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(9));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_AUTO));
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(25000));
    opus_encoder_ctl(enc, OPUS_SET_VBR(1));
    opus_encoder_ctl(enc, OPUS_SET_VBR_CONSTRAINT(1));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(9));
    opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(1));
    opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(loss));
    opus_encoder_ctl(enc, OPUS_SET_DTX(1));
    opus_encoder_ctl(enc, OPUS_SET_FORCE_CHANNELS(OPUS_AUTO));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    opus_encoder_ctl(enc, OPUS_SET_LSB_DEPTH(16));
    opus_encoder_ctl(enc, OPUS_SET_MAX_BANDWIDTH(OPUS_BANDWIDTH_WIDEBAND));
    opus_encoder_ctl(enc, OPUS_GET_LOOKAHEAD(&lookahead));
    frame = RATE / 1000 * frame_ms;
    per_tick = 1000 / frame_ms;
    target = total + lookahead;
    cap = (int) (target / frame + 2);
    packets = malloc(sizeof(*packets) * cap);
    lens = malloc(sizeof(*lens) * cap);
    while (coded < target) {
        int index = count, len;
        opus_uint32 range;
        unsigned char *packet = malloc(1500);
        if (schedule && index % per_tick == 0) {
            int tick = (index / per_tick) % 10;
            opus_int32 bitrate;
            opus_encoder_ctl(enc, OPUS_SET_BITRATE(SCHEDULE_BITRATE[tick]));
            opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(SCHEDULE_LOSS[tick]));
            opus_encoder_ctl(enc, OPUS_SET_VBR(SCHEDULE_VBR[tick]));
            opus_encoder_ctl(enc, OPUS_SET_VBR_CONSTRAINT(SCHEDULE_VBR[tick]));
            opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(SCHEDULE_COMPLEXITY[tick]));
            opus_encoder_ctl(enc, OPUS_SET_MAX_BANDWIDTH(SCHEDULE_BANDWIDTH[tick]));
            opus_encoder_ctl(enc, OPUS_GET_BITRATE(&bitrate));
            be32(state, (unsigned) bitrate);
        }
        if (index == enc_reset) opus_encoder_ctl(enc, OPUS_RESET_STATE);
        for (i = 0; i < frame; i++) {
            long sample = position + i;
            buffer[i] = sample < total ? pcm[sample] : 0;
        }
        position += frame;
        len = opus_encode(enc, buffer, frame, packet, 1500);
        if (len <= 0) {
            fprintf(stderr, "encode failed: %d\n", len);
            return 1;
        }
        opus_encoder_ctl(enc, OPUS_GET_FINAL_RANGE(&range));
        be32(bit, (unsigned) len);
        be32(bit, range);
        fwrite(packet, 1, len, bit);
        be32(state, len > 1 && opus_packet_has_lbrr(packet, len) > 0 ? 1 : 0);
        be32(state, (unsigned) opus_packet_get_nb_samples(packet, len, RATE));
        be32(state, (unsigned) opus_packet_get_bandwidth(packet));
        packets[count] = packet;
        lens[count] = len;
        count++;
        coded += frame;
    }
    be32(state, (unsigned) lookahead);
    received = malloc(sizeof(int) * count);
    for (i = 0; i < count; i++) received[i] = 1;
    rng = (unsigned long long) seed * 0x9E3779B97F4A7C15ULL + 1;
    for (i = 1; i < count; i++) {
        if (next(&rng) % 100 < (unsigned) mask) {
            received[i] = 0;
            if (next(&rng) % 5 == 0) {
                int burst = 1 + (int) (next(&rng) % 2), k;
                for (k = 1; k <= burst && i + k < count; k++) received[i + k] = 0;
                i += burst;
            }
        }
    }
    dec = opus_decoder_create(RATE, 1, &err);
    opus_decoder_ctl(dec, OPUS_SET_COMPLEXITY(0));
    for (i = 0; i < count; i++) {
        if (i == dec_reset) opus_decoder_ctl(dec, OPUS_RESET_STATE);
        if (received[i]) {
            record(dec, opus_decode(dec, packets[i], lens[i], out, 5760, 0), out, state, decoded);
        } else if (i + 1 < count && received[i + 1]) {
            int duration = opus_packet_get_nb_samples(packets[i + 1], lens[i + 1], RATE);
            record(dec, opus_decode(dec, packets[i + 1], lens[i + 1], out, duration, 1), out, state, decoded);
        } else if (i % 2 == 0) {
            record(dec, opus_decode(dec, NULL, 0, out, frame, 0), out, state, decoded);
        } else {
            int k;
            for (k = 0; k < frame / 320; k++) record(dec, opus_decode(dec, NULL, 0, out, 320, 0), out, state, decoded);
        }
    }
    fclose(bit);
    fclose(decoded);
    fclose(state);
    return 0;
}
