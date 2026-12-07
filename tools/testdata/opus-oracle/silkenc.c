/* Reference harness of SilkEncoderBitExactTest: encodes the test signal of SilkEncoderHarness.signal with silk_Encode
   the way SilkEncoderHarness.encode does (the SILK-only path of the Opus encoder), and writes the packets as
   [int32 LE length][uint32 LE final range][payload].

   silkenc <out.bin> <api rate> <api channels> <internal channels> <max internal> <min internal> <desired internal>
           <payload ms> <bitrate> <complexity> <cbr> <dtx> <fec> <loss> <prefill first> <activity mode> <schedule>
           <signal>

   The signal (3 s, or 6 s with the schedule, seed 0x5EED1234) is generated with the C library's sin, exp and log,
   which give the same int16 samples as the StrictMath of the Java generator. */
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "opus.h"
#include "API.h"
#include "entenc.h"
#include "arch.h"
#include "float_cast.h"

#define LCG(r) ((r) * 6364136223846793005ULL + 1442695040888963407ULL)
#define UNIT(r) ((double) ((r) >> 11) * 0x1.0p-53)

static short clamp16(long v) {
    return (short) (v < -32768 ? -32768 : v > 32767 ? 32767 : v);
}

static long round_half_up(double v) {
    return (long) floor(v + 0.5);
}

static double formant(double f, double center, double bandwidth) {
    double d = (f - center) / bandwidth;
    return 1.0 / (1.0 + d * d);
}

/* SilkEncoderHarness.speechLike */
static short *speech_like(int fs, int channels, double seconds, unsigned long long rng, int *count) {
    int n = (int) (fs * seconds), t = 0, segment = 0;
    short *out = calloc((size_t) n * channels, sizeof(short));
    double phases[128] = {0}, lp_state = 0, hp_state = 0;
    while (t < n) {
        int kind, len, f0, f1, f2, f3, i;
        double amp;
        rng = LCG(rng);
        kind = (int) ((rng >> 33) % 5);
        rng = LCG(rng);
        len = (int) (fs * (0.12 + ((rng >> 40) % 1000) / 3000.0));
        f0 = 90 + (segment * 37 % 160);
        f1 = 300 + (segment * 131 % 600);
        f2 = 900 + (segment * 211 % 1500);
        f3 = 2200 + (segment * 97 % 900);
        amp = 0.08 + (segment % 7) * 0.05;
        for (i = 0; i < len && t < n; i++, t++) {
            double env = fmin(1.0, (i < len - i ? i : len - i) / (0.02 * fs)), v;
            long s;
            if (kind <= 2) {
                double f = f0 * (1 + 0.03 * sin(2 * M_PI * 5.5 * t / fs)) * (1 + 0.1 * i / (double) len);
                int harmonics = (int) fmin(128, (fs / 2.0) / f), k;
                v = 0;
                for (k = 1; k <= harmonics; k++) {
                    double hf = k * f, a;
                    phases[k - 1] += 2 * M_PI * hf / fs;
                    if (phases[k - 1] > 2 * M_PI) phases[k - 1] -= 2 * M_PI;
                    a = 1.0 / k * (formant(hf, f1, 90) + 0.7 * formant(hf, f2, 120) + 0.4 * formant(hf, f3, 200));
                    v += a * sin(phases[k - 1]);
                }
                v *= amp * 0.35;
            } else if (kind == 3) {
                double white;
                rng = LCG(rng);
                white = UNIT(rng) * 2 - 1;
                hp_state = white - 0.85 * hp_state;
                v = hp_state * amp * 0.5;
            } else {
                double white;
                rng = LCG(rng);
                white = UNIT(rng) * 2 - 1;
                lp_state = 0.9 * lp_state + 0.1 * white;
                v = lp_state * 0.002;
            }
            v *= env;
            s = round_half_up(v * 32767);
            out[t * channels] = clamp16(s);
            if (channels == 2) {
                int noise;
                rng = LCG(rng);
                noise = (int) ((long long) (rng >> 58) - 32);
                out[t * channels + 1] = clamp16(round_half_up(v * 32767 * (0.6 + 0.3 * sin(2 * M_PI * 0.3 * t / fs))) + noise);
            }
        }
        segment++;
    }
    *count = n;
    return out;
}

/* SilkEncoderHarness.signal */
static short *make_signal(int kind, int fs, int channels, double seconds, unsigned long long rng, int *count) {
    int n = (int) (fs * seconds), t;
    short *out;
    if (kind == 0) return speech_like(fs, channels, seconds, rng, count);
    out = calloc((size_t) n * channels, sizeof(short));
    for (t = 0; t < n; t++) {
        double v;
        long sample;
        switch (kind) {
            case 1: {
                static const double roots[4] = {220, 261.63, 196, 246.94};
                double f = roots[(t / (fs / 2)) % 4];
                int k;
                v = 0;
                for (k = 1; k <= 6; k++) {
                    v += sin(2 * M_PI * f * k * t / fs) / (k * k)
                         + 0.6 * sin(2 * M_PI * f * 1.2599 * k * t / fs) / (k * k)
                         + 0.5 * sin(2 * M_PI * f * 1.4983 * k * t / fs) / (k * k);
                }
                v *= 0.25;
                break;
            }
            case 2:
                rng = LCG(rng);
                v = (UNIT(rng) * 2 - 1) * 1.4;
                break;
            case 3:
                rng = LCG(rng);
                v = ((rng >> 40) % 997 == 0) ? 0.9 : (UNIT(rng) - 0.5) * 0.0005;
                break;
            case 5:
                v = (t / (fs / 200)) % 2 == 0 ? 1.0 : -1.0;
                break;
            case 6:
                v = 1.0;
                break;
            case 7:
                v = (t & 1) == 0 ? 1.0 : -1.01;
                break;
            case 8:
                v = 0;
                break;
            default: {
                double start = 50.0, end = fs / 2.2, k = log(end / start) / seconds;
                double phase = 2 * M_PI * start * (exp(k * t / fs) - 1) / k;
                v = 0.5 * sin(phase);
            }
        }
        sample = round_half_up(v * 32767);
        out[t * channels] = clamp16(sample);
        if (channels == 2) out[t * channels + 1] = clamp16(round_half_up(v * 32767 * 0.7));
    }
    *count = n;
    return out;
}

static void le32(FILE *f, unsigned v) {
    unsigned char b[4] = {(unsigned char) v, (unsigned char) (v >> 8), (unsigned char) (v >> 16), (unsigned char) (v >> 24)};
    fwrite(b, 1, 4, f);
}

static int encode(void *enc, silk_EncControlStruct *ctl, const short *pcm, int samples, int channels, ec_enc *rc,
                  opus_int32 *bytes, int prefill, int activity) {
#ifdef RES2INT16
    static opus_res in[48000 * 2];
    int i;
    for (i = 0; i < samples * channels; i++) in[i] = INT16TORES(pcm[i]);
    return silk_Encode(enc, ctl, in, samples, rc, bytes, prefill, activity);
#else
    (void) channels;
    return silk_Encode(enc, ctl, pcm, samples, rc, bytes, prefill, activity);
#endif
}

int main(int argc, char **argv) {
    FILE *out;
    int api_fs, ch_api, ch_int, max_int, min_int, desired, payload_ms, bitrate, complexity, cbr, dtx, fec, loss;
    int prefill, activity_mode, schedule, kind, count, n, pos, packet = 0, size;
    short *pcm;
    void *enc;
    silk_EncControlStruct ctl;
    unsigned char buf[1275];
    if (argc != 19) {
        fprintf(stderr, "usage: silkenc out.bin <17 configuration fields>\n");
        return 2;
    }
    out = fopen(argv[1], "wb");
    api_fs = atoi(argv[2]); ch_api = atoi(argv[3]); ch_int = atoi(argv[4]); max_int = atoi(argv[5]);
    min_int = atoi(argv[6]); desired = atoi(argv[7]); payload_ms = atoi(argv[8]); bitrate = atoi(argv[9]);
    complexity = atoi(argv[10]); cbr = atoi(argv[11]); dtx = atoi(argv[12]); fec = atoi(argv[13]);
    loss = atoi(argv[14]); prefill = atoi(argv[15]); activity_mode = atoi(argv[16]); schedule = atoi(argv[17]);
    kind = atoi(argv[18]);
    pcm = make_signal(kind, api_fs, ch_api, schedule ? 6.0 : 3.0, 0x5EED1234ULL, &count);
#ifdef RES2INT16
    silk_Get_Encoder_Size(&size, ch_api);
    enc = calloc(1, size);
    silk_InitEncoder(enc, ch_api, 0, &ctl);
#else
    silk_Get_Encoder_Size(&size);
    enc = calloc(1, size);
    silk_InitEncoder(enc, 0, &ctl);
#endif
    n = payload_ms * api_fs / 1000;
    for (pos = 0; pos + n * ch_api <= count * ch_api; pos += n * ch_api) {
        const short *frame = pcm + pos;
        int phase = (packet / 20) % 4, s_bitrate = bitrate, s_desired = desired, s_ch_int = ch_int;
        int s_complexity = complexity, s_loss = loss, s_can_switch = 0, s_to_mono = 0, max_data_bytes, activity, ret;
        opus_int32 n_bytes;
        ec_enc rc;
        if (schedule) {
            int rates[4] = {bitrate, bitrate / 2, bitrate * 2 > 40000 ? 40000 : bitrate * 2, bitrate};
            static const int des[4] = {16000, 8000, 12000, 16000};
            s_bitrate = rates[phase];
            s_desired = des[phase] > max_int ? max_int : des[phase];
            if (s_desired < min_int) s_desired = min_int;
            s_can_switch = (packet % 20) == 19;
            if (ch_api == 2 && ch_int == 2) {
                s_ch_int = phase == 2 ? 1 : 2;
                s_to_mono = phase == 1 && (packet % 20) == 19;
            }
            s_complexity = phase == 2 ? (complexity > 3 ? complexity - 3 : 0) : complexity;
            s_loss = (loss * (phase + 1)) % 50;
        }
        ctl.nChannelsAPI = ch_api;
        ctl.nChannelsInternal = s_ch_int;
        ctl.API_sampleRate = api_fs;
        ctl.maxInternalSampleRate = max_int;
        ctl.minInternalSampleRate = min_int;
        ctl.desiredInternalSampleRate = s_desired;
        ctl.payloadSize_ms = payload_ms;
        ctl.bitRate = s_bitrate;
        ctl.packetLossPercentage = s_loss;
        ctl.complexity = s_complexity;
        ctl.useInBandFEC = fec;
        ctl.LBRR_coded = fec;
        ctl.useDTX = dtx;
        ctl.useCBR = cbr;
        ctl.toMono = s_to_mono;
        ctl.opusCanSwitch = s_can_switch;
        ctl.reducedDependency = 0;
        max_data_bytes = cbr ? s_bitrate * payload_ms / 8000 : 1275;
        if (max_data_bytes > 1275) max_data_bytes = 1275;
        ctl.maxBits = (max_data_bytes - 1) * 8;
        activity = activity_mode == 0 ? -1 : ((packet / 7) % 3 == 0 ? 0 : 1);
        if (prefill && packet == 0) {
            int pn = api_fs / 100, i;
            short *pre = malloc(sizeof(short) * pn * ch_api);
            opus_int32 zero = 0;
            for (i = 0; i < pn * ch_api; i++) pre[i] = (short) (frame[i % (n * ch_api)] / 4);
            ret = encode(enc, &ctl, pre, pn, ch_api, NULL, &zero, 1, activity);
            if (ret != 0) {
                fprintf(stderr, "prefill error %d\n", ret);
                return 1;
            }
            free(pre);
        }
        ec_enc_init(&rc, buf, max_data_bytes - 1);
        n_bytes = max_data_bytes - 1;
        ret = encode(enc, &ctl, frame, n, ch_api, &rc, &n_bytes, 0, activity);
        if (ret != 0) {
            fprintf(stderr, "encode error %d at packet %d\n", ret, packet);
            return 1;
        }
        ec_enc_done(&rc);
        le32(out, (unsigned) n_bytes);
        le32(out, rc.rng);
        fwrite(buf, 1, n_bytes > 0 ? n_bytes : 0, out);
        packet++;
    }
    fclose(out);
    return 0;
}
