/* Reference harness of CeltGoldenTest: drives the CELT layer of libopus directly.

   celt enc <out.bit> <rate> <channels> <frame> <bitrate> <vbr> <cvbr> <complexity> <prediction> <analysis>
            <lsb_depth> <start_band> <lfe> <mask> <silk> <phase_inv_disabled> <stream_channels> <loss_perc>
       Encodes the 3 s test signal of CeltEncodeHarness.signal frame by frame with celt_encode_with_ec (1275-byte
       range coder, the CELT_SET_ANALYSIS and CELT_SET_SILK_INFO patterns of CeltEncodeHarness.encode) and writes
       the packets in opus_demo form (length BE32, final range BE32, payload).
   celt raw <in.bit> <out.f32> <rate> <channels> <frame48> <start_band> <stream_channels> <loss_every>
       Decodes the raw CELT frames of an "enc" stream with celt_decode_with_ec at the rate, concealing every
       loss_every-th frame (1-based, 0 for none) with a NULL frame, like CeltOnlyHarness.decodeRaw.
   celt bit <in.bit> <out.f32> <rate> <channels> <loss_every> <burst>
       Decodes the CELT-only packets of an opus_demo stream like CeltOnlyHarness.decode: the Opus framing (codes 0
       to 3, end band per bandwidth, stream channels from the TOC) around celt_decode_with_ec; a packet n (1-based)
       with n % loss_every == 0 (burst 1) or n % loss_every < burst and n > burst is concealed with NULL frames of
       the last packet's frame size.

   Both decoders print the number of packets whose final range differs from the stream's, and write the
   interleaved float output. */
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "opus.h"
#include "celt.h"
#include "entenc.h"
#include "entdec.h"

static void be32(FILE *f, unsigned v) {
    unsigned char b[4] = {(unsigned char)(v >> 24), (unsigned char)(v >> 16), (unsigned char)(v >> 8), (unsigned char)v};
    fwrite(b, 1, 4, f);
}

static unsigned rd32(const unsigned char *b) {
    return ((unsigned) b[0] << 24) | ((unsigned) b[1] << 16) | ((unsigned) b[2] << 8) | b[3];
}

/* CeltEncodeHarness.signal */
static float *signal(int rate, int channels, double seconds, int *count) {
    int n = (int) (rate * seconds), i;
    float *out = calloc((size_t) n * channels, sizeof(float));
    unsigned long long seed = 0x12345678ULL;
    double phase = 0, phase2 = 0;
    for (i = 0; i < n; i++) {
        double t = (double) i / rate;
        double f0 = 110.0 * pow(4.0, t / seconds);
        double tone, noise, sample, click_pos;
        phase += 2 * M_PI * f0 / rate;
        phase2 += 2 * M_PI * 1234.5 / rate;
        tone = 0.30 * sin(phase) + 0.15 * sin(2 * phase + 0.3) + 0.08 * sin(3 * phase + 1.1) + 0.04 * sin(7 * phase);
        seed = seed * 6364136223846793005ULL + 1442695040888963407ULL;
        noise = ((double) (seed >> 33) / (double) (1ULL << 31)) - 0.5;
        sample = tone;
        if (t >= 1.0 && t < 1.3) sample += 0.4 * noise;
        click_pos = fmod(t, 0.37);
        if (click_pos < 32.0 / rate) sample += 0.8 * exp(-click_pos * rate / 6.0);
        if (t >= 2.0 && t < 2.2) sample = 0;
        if (t >= 2.5 && t < 2.7) sample *= 3.5;
        out[i * channels] = (float) sample;
        if (channels == 2) {
            float delayed = i >= 17 ? out[(i - 17) * channels] : 0.f;
            out[i * channels + 1] = (float) (0.7 * delayed + 0.1 * sin(phase2) + 0.02 * noise);
        }
    }
    *count = n;
    return out;
}

static int encode(char **argv) {
    FILE *out = fopen(argv[0], "wb");
    int rate = atoi(argv[1]), channels = atoi(argv[2]), frame = atoi(argv[3]), bitrate = atoi(argv[4]);
    int vbr = atoi(argv[5]), cvbr = atoi(argv[6]), complexity = atoi(argv[7]), prediction = atoi(argv[8]);
    int analysis = atoi(argv[9]), lsb = atoi(argv[10]), start = atoi(argv[11]), lfe = atoi(argv[12]);
    int mask = atoi(argv[13]), silk = atoi(argv[14]), inv = atoi(argv[15]), stream_channels = atoi(argv[16]);
    int loss = atoi(argv[17]);
    int count, n = 0, off, i;
    float *pcm = signal(rate, channels, 3.0, &count);
    CELTEncoder *st = malloc(celt_encoder_get_size(channels));
    unsigned char buf[1275];
    opus_val16 energy_mask[42];
    AnalysisInfo info;
    SILKInfo silk_info;
    celt_encoder_init(st, rate, channels, 0);
    opus_custom_encoder_ctl(st, CELT_SET_SIGNALLING(0));
    opus_custom_encoder_ctl(st, OPUS_SET_COMPLEXITY(complexity));
    opus_custom_encoder_ctl(st, OPUS_SET_BITRATE(bitrate));
    opus_custom_encoder_ctl(st, OPUS_SET_VBR(vbr));
    opus_custom_encoder_ctl(st, OPUS_SET_VBR_CONSTRAINT(cvbr));
    opus_custom_encoder_ctl(st, CELT_SET_PREDICTION(prediction));
    opus_custom_encoder_ctl(st, OPUS_SET_LSB_DEPTH(lsb));
    opus_custom_encoder_ctl(st, CELT_SET_START_BAND(start));
    opus_custom_encoder_ctl(st, OPUS_SET_LFE(lfe));
    opus_custom_encoder_ctl(st, OPUS_SET_PHASE_INVERSION_DISABLED(inv));
    opus_custom_encoder_ctl(st, CELT_SET_CHANNELS(stream_channels));
    opus_custom_encoder_ctl(st, OPUS_SET_PACKET_LOSS_PERC(loss));
    if (mask) {
        for (i = 0; i < 42; i++) energy_mask[i] = (float) ((i * 7) % 13) / 8.0f - 1.0f;
        opus_custom_encoder_ctl(st, OPUS_SET_ENERGY_MASK(energy_mask));
    }
    for (off = 0; off + frame * channels <= count * channels; off += frame * channels) {
        ec_enc enc;
        opus_uint32 rng;
        int ret;
        if (analysis) {
            memset(&info, 0, sizeof(info));
            info.valid = 1;
            info.tonality = (float) (n % 11) / 10.0f;
            info.tonality_slope = (float) ((n % 7) - 3) / 20.0f;
            info.noisiness = (float) (n % 5) / 5.0f;
            info.activity = (float) (n % 9) / 8.0f;
            info.music_prob = (float) (n % 13) / 12.0f;
            info.music_prob_min = info.music_prob / 2;
            info.music_prob_max = info.music_prob;
            info.bandwidth = 12 + (n % 9);
            info.activity_probability = (float) (n % 6) / 5.0f;
            info.max_pitch_ratio = (float) (4 + (n % 5)) / 8.0f;
            for (i = 0; i < 19; i++) info.leak_boost[i] = (unsigned char) ((n * 3 + i * 5) % 64);
            opus_custom_encoder_ctl(st, CELT_SET_ANALYSIS(&info));
        }
        if (silk) {
            memset(&silk_info, 0, sizeof(silk_info));
            silk_info.signalType = n % 3;
            silk_info.offset = (n % 2) != 0 ? 60 : 140;
            opus_custom_encoder_ctl(st, CELT_SET_SILK_INFO(&silk_info));
        }
        memset(buf, 0, sizeof(buf));
        ec_enc_init(&enc, buf, 1275);
        ret = celt_encode_with_ec(st, pcm + off, frame, NULL, 1275, &enc);
        if (ret < 0) {
            fprintf(stderr, "encode error %d at frame %d\n", ret, n);
            return 1;
        }
        opus_custom_encoder_ctl(st, OPUS_GET_FINAL_RANGE(&rng));
        be32(out, (unsigned) ret);
        be32(out, rng);
        fwrite(buf, 1, ret, out);
        n++;
    }
    fclose(out);
    return 0;
}

typedef struct {
    unsigned char *data;
    int len;
    opus_uint32 rng;
} Packet;

static Packet *read_bit(const char *path, int *count) {
    FILE *in = fopen(path, "rb");
    Packet *packets = NULL;
    int n = 0, cap = 0;
    unsigned char hdr[8];
    while (fread(hdr, 1, 8, in) == 8) {
        int len = (int) rd32(hdr);
        if (n == cap) {
            cap = cap ? 2 * cap : 256;
            packets = realloc(packets, cap * sizeof(Packet));
        }
        packets[n].data = malloc(len > 0 ? len : 1);
        if (fread(packets[n].data, 1, len, in) != (size_t) len) break;
        packets[n].len = len;
        packets[n].rng = rd32(hdr + 4);
        n++;
    }
    fclose(in);
    *count = n;
    return packets;
}

static int decode_raw(char **argv) {
    int count, i, mismatches = 0;
    Packet *packets = read_bit(argv[0], &count);
    FILE *out = fopen(argv[1], "wb");
    int rate = atoi(argv[2]), channels = atoi(argv[3]), frame48 = atoi(argv[4]), start = atoi(argv[5]);
    int stream_channels = atoi(argv[6]), loss_every = atoi(argv[7]);
    int frame = frame48 * rate / 48000;
    float pcm[960 * 2];
    CELTDecoder *st = malloc(celt_decoder_get_size(channels));
    celt_decoder_init(st, rate, channels);
    opus_custom_decoder_ctl(st, CELT_SET_START_BAND(start));
    opus_custom_decoder_ctl(st, CELT_SET_CHANNELS(stream_channels));
    for (i = 0; i < count; i++) {
        int ret;
        if (loss_every > 0 && (i + 1) % loss_every == 0) {
            ret = celt_decode_with_ec(st, NULL, 0, pcm, frame, NULL, 0);
        } else {
            opus_uint32 rng;
            ret = celt_decode_with_ec(st, packets[i].data, packets[i].len, pcm, frame, NULL, 0);
            opus_custom_decoder_ctl(st, OPUS_GET_FINAL_RANGE(&rng));
            if (rng != packets[i].rng) mismatches++;
        }
        if (ret < 0) {
            fprintf(stderr, "decode error %d\n", ret);
            return 1;
        }
        fwrite(pcm, sizeof(float), ret * channels, out);
    }
    fclose(out);
    printf("%d\n", mismatches);
    return 0;
}

static int end_band(int toc) {
    int config = toc >> 3;
    return config < 20 ? 13 : config < 24 ? 17 : config < 28 ? 19 : 21;
}

static int decode_bit(char **argv) {
    int count, n, mismatches = 0;
    Packet *packets = read_bit(argv[0], &count);
    FILE *out = fopen(argv[1], "wb");
    int rate = atoi(argv[2]), channels = atoi(argv[3]), loss_every = atoi(argv[4]), burst = atoi(argv[5]);
    int ds = 48000 / rate, last_frame = 960 / ds;
    static float pcm[5760 * 2];
    CELTDecoder *st = malloc(celt_decoder_get_size(channels));
    celt_decoder_init(st, rate, channels);
    for (n = 1; n <= count; n++) {
        const unsigned char *data = packets[n - 1].data;
        const unsigned char *frames[48];
        opus_int16 sizes[48];
        unsigned char toc;
        int frame_size, nb_frames, produced = 0, lost;
        if ((data[0] >> 3) < 16) {
            fprintf(stderr, "not a CELT-only packet\n");
            return 1;
        }
        nb_frames = opus_packet_parse(data, packets[n - 1].len, &toc, frames, sizes, NULL);
        if (nb_frames < 0) {
            fprintf(stderr, "malformed packet %d\n", n);
            return 1;
        }
        frame_size = (120 << ((toc >> 3) & 3)) / ds;
        lost = loss_every > 0 && (burst == 1 ? n % loss_every == 0 : (n % loss_every < burst && n > burst));
        if (lost) {
            int samples = frame_size * nb_frames;
            while (produced < samples) {
                int chunk = samples - produced < last_frame ? samples - produced : last_frame;
                int ret = celt_decode_with_ec(st, NULL, 0, pcm + produced * channels, chunk, NULL, 0);
                if (ret < 0) {
                    fprintf(stderr, "plc error %d\n", ret);
                    return 1;
                }
                produced += ret;
            }
        } else {
            int f;
            opus_uint32 rng;
            opus_custom_decoder_ctl(st, CELT_SET_END_BAND(end_band(toc)));
            opus_custom_decoder_ctl(st, CELT_SET_CHANNELS((toc & 4) ? 2 : 1));
            opus_custom_decoder_ctl(st, CELT_SET_START_BAND(0));
            for (f = 0; f < nb_frames; f++) {
                int ret = celt_decode_with_ec(st, frames[f], sizes[f], pcm + produced * channels, frame_size, NULL, 0);
                if (ret < 0) {
                    fprintf(stderr, "decode error %d at packet %d\n", ret, n);
                    return 1;
                }
                produced += ret;
            }
            last_frame = frame_size;
            opus_custom_decoder_ctl(st, OPUS_GET_FINAL_RANGE(&rng));
            if (rng != packets[n - 1].rng) mismatches++;
        }
        fwrite(pcm, sizeof(float), produced * channels, out);
    }
    fclose(out);
    printf("%d\n", mismatches);
    return 0;
}

int main(int argc, char **argv) {
    if (argc > 1 && !strcmp(argv[1], "enc") && argc == 20) return encode(argv + 2);
    if (argc > 1 && !strcmp(argv[1], "raw") && argc == 10) return decode_raw(argv + 2);
    if (argc > 1 && !strcmp(argv[1], "bit") && argc == 8) return decode_bit(argv + 2);
    fprintf(stderr, "usage: celt enc|raw|bit ...\n");
    return 2;
}
