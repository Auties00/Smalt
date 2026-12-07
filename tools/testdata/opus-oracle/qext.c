/* Reference harness of OpusQextGoldenTest: the libopus 1.6.1 build with ENABLE_QEXT (the quality extension: 96 kHz
   and the extension payload of id 124).

   qext enc <in.pcm> <out.bit> <rate> <channels> <family|s> <voip|audio|lowdelay|silk|celt> <bitrate|max>
            <vbr|cvbr|cbr> <complexity> <frame_us> <qext 0|1>
       Encodes interleaved s16le PCM with opus_encode_float (family "s") or opus_multistream_encode_float
       (opus_multistream_surround_encoder_create with the family) and OPUS_SET_QEXT, and writes the packets in
       opus_demo form (length BE32, final range BE32, payload). The input is padded with silence until the coded
       length reaches the input length plus the look-ahead, like msenc.c. Prints streams, coupled streams,
       look-ahead, packets and the mapping.
   qext dec <in.bit> <out.f32> <rate> <channels> <s|streams,coupled,mapping...> <loss_every> <ignore 0|1>
       Decodes an opus_demo bitstream with opus_decode_float or opus_multistream_decode_float at the rate (with
       OPUS_SET_IGNORE_EXTENSIONS when ignore is 1); packet n (0-based) with loss_every > 0 and
       n % loss_every == loss_every - 1 is concealed with a NULL packet of the last packet duration. Writes the
       interleaved float output and prints the number of packets whose final range differs from the stream's. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "opus.h"
#include "opus_multistream.h"

static void be32(FILE *f, unsigned v) {
    unsigned char b[4] = {(unsigned char)(v >> 24), (unsigned char)(v >> 16), (unsigned char)(v >> 8), (unsigned char)v};
    fwrite(b, 1, 4, f);
}

static unsigned rd32(const unsigned char *b) {
    return (unsigned)b[0] << 24 | (unsigned)b[1] << 16 | (unsigned)b[2] << 8 | b[3];
}

static int encode(int argc, char **argv) {
    if (argc < 13) {
        fprintf(stderr, "usage\n");
        return 2;
    }
    FILE *in = fopen(argv[2], "rb");
    fseek(in, 0, SEEK_END);
    long bytes = ftell(in);
    fseek(in, 0, SEEK_SET);
    short *pcm = malloc(bytes);
    fread(pcm, 1, bytes, in);
    fclose(in);
    FILE *out = fopen(argv[3], "wb");
    int rate = atoi(argv[4]);
    int channels = atoi(argv[5]);
    int single = strcmp(argv[6], "s") == 0;
    int family = single ? 0 : atoi(argv[6]);
    int app = strcmp(argv[7], "voip") == 0 ? OPUS_APPLICATION_VOIP
            : strcmp(argv[7], "audio") == 0 ? OPUS_APPLICATION_AUDIO
            : strcmp(argv[7], "silk") == 0 ? OPUS_APPLICATION_RESTRICTED_SILK
            : strcmp(argv[7], "celt") == 0 ? OPUS_APPLICATION_RESTRICTED_CELT : OPUS_APPLICATION_RESTRICTED_LOWDELAY;
    int bitrate = strcmp(argv[8], "max") == 0 ? OPUS_BITRATE_MAX : atoi(argv[8]);
    int vbr = strcmp(argv[9], "cbr") != 0;
    int cvbr = strcmp(argv[9], "cvbr") == 0;
    int complexity = atoi(argv[10]);
    int frame = (int)((long long)rate * atoi(argv[11]) / 1000000);
    int qext = atoi(argv[12]);
    int err = 0, streams = 1, coupled = channels - 1;
    unsigned char mapping[256] = {0, 1};
    OpusEncoder *enc = NULL;
    OpusMSEncoder *ms = NULL;
    if (single) {
        enc = opus_encoder_create(rate, channels, app, &err);
    } else {
        ms = opus_multistream_surround_encoder_create(rate, channels, family, &streams, &coupled, mapping, app, &err);
    }
    if (err != OPUS_OK) {
        fprintf(stderr, "create failed %d\n", err);
        return 1;
    }
#define CTL(x) (single ? opus_encoder_ctl(enc, x) : opus_multistream_encoder_ctl(ms, x))
    CTL(OPUS_SET_BITRATE(bitrate));
    CTL(OPUS_SET_VBR(vbr));
    CTL(OPUS_SET_VBR_CONSTRAINT(cvbr));
    CTL(OPUS_SET_COMPLEXITY(complexity));
    if (CTL(OPUS_SET_QEXT(qext)) != OPUS_OK) {
        fprintf(stderr, "OPUS_SET_QEXT failed: not an ENABLE_QEXT build\n");
        return 1;
    }
    opus_int32 lookahead;
    CTL(OPUS_GET_LOOKAHEAD(&lookahead));
    long total = bytes / 2 / channels;
    long long target = total + lookahead;
    float *buf = malloc(sizeof(float) * frame * channels);
    static unsigned char packet[3825 * 6 * 255 + 7 * 255];
    long long coded = 0, position = 0;
    int count = 0;
    while (coded < target && total > 0) {
        for (int i = 0; i < frame * channels; i++) {
            long long s = position * channels + i;
            buf[i] = (1.0f / 32768) * (s < (long long)total * channels ? pcm[s] : 0);
        }
        position += frame;
        opus_uint32 range;
        int len = single ? opus_encode_float(enc, buf, frame, packet, 3825 * 6)
                : opus_multistream_encode_float(ms, buf, frame, packet, streams * (6 * 3825 + 12 + 2));
        if (len < 0) {
            fprintf(stderr, "encode failed %d at %d\n", len, count);
            return 1;
        }
        CTL(OPUS_GET_FINAL_RANGE(&range));
        be32(out, (unsigned)len);
        be32(out, range);
        fwrite(packet, 1, len, out);
        coded += frame;
        count++;
    }
    fclose(out);
    printf("streams=%d coupled=%d lookahead=%d packets=%d mapping=", streams, coupled, lookahead, count);
    for (int i = 0; i < channels; i++) printf("%d%s", mapping[i], i + 1 < channels ? "," : "\n");
    return 0;
}

static int decode(int argc, char **argv) {
    if (argc < 9) {
        fprintf(stderr, "usage\n");
        return 2;
    }
    FILE *in = fopen(argv[2], "rb");
    fseek(in, 0, SEEK_END);
    long bytes = ftell(in);
    fseek(in, 0, SEEK_SET);
    unsigned char *bits = malloc(bytes);
    fread(bits, 1, bytes, in);
    fclose(in);
    FILE *out = fopen(argv[3], "wb");
    int rate = atoi(argv[4]);
    int channels = atoi(argv[5]);
    int single = strcmp(argv[6], "s") == 0;
    int loss_every = atoi(argv[7]);
    int ignore = atoi(argv[8]);
    int err = OPUS_OK, streams = 1, coupled = 0;
    unsigned char mapping[256];
    OpusDecoder *dec = NULL;
    OpusMSDecoder *ms = NULL;
    if (single) {
        dec = opus_decoder_create(rate, channels, &err);
    } else {
        const char *p = argv[6];
        streams = (int)strtol(p, (char **)&p, 10);
        coupled = (int)strtol(p + 1, (char **)&p, 10);
        for (int i = 0; i < channels; i++) mapping[i] = (unsigned char)strtol(p + 1, (char **)&p, 10);
        ms = opus_multistream_decoder_create(rate, channels, streams, coupled, mapping, &err);
    }
    if (err != OPUS_OK) {
        fprintf(stderr, "decoder create failed %d\n", err);
        return 1;
    }
#define DCTL(x) (single ? opus_decoder_ctl(dec, x) : opus_multistream_decoder_ctl(ms, x))
    if (ignore && DCTL(OPUS_SET_IGNORE_EXTENSIONS(1)) != OPUS_OK) {
        fprintf(stderr, "OPUS_SET_IGNORE_EXTENSIONS failed\n");
        return 1;
    }
    float *pcm = malloc(sizeof(float) * rate / 1000 * 120 * channels);
    int max = rate / 1000 * 120;
    long pos = 0;
    int n = 0, mismatches = 0;
    while (pos + 8 <= bytes) {
        int len = (int)rd32(bits + pos);
        unsigned range = rd32(bits + pos + 4);
        pos += 8;
        if (pos + len > bytes) break;
        int samples;
        if (loss_every > 0 && n % loss_every == loss_every - 1) {
            opus_int32 duration;
            DCTL(OPUS_GET_LAST_PACKET_DURATION(&duration));
            samples = single ? opus_decode_float(dec, NULL, 0, pcm, duration, 0)
                    : opus_multistream_decode_float(ms, NULL, 0, pcm, duration, 0);
        } else {
            samples = single ? opus_decode_float(dec, bits + pos, len, pcm, max, 0)
                    : opus_multistream_decode_float(ms, bits + pos, len, pcm, max, 0);
            opus_uint32 final_range;
            DCTL(OPUS_GET_FINAL_RANGE(&final_range));
            if (final_range != range) mismatches++;
        }
        if (samples < 0) {
            fprintf(stderr, "packet %d: %d\n", n, samples);
            return 1;
        }
        fwrite(pcm, sizeof(float), (size_t)samples * channels, out);
        pos += len;
        n++;
    }
    fclose(out);
    printf("%d\n", mismatches);
    return 0;
}

int main(int argc, char **argv) {
    if (argc > 1 && strcmp(argv[1], "enc") == 0) return encode(argc, argv);
    if (argc > 1 && strcmp(argv[1], "dec") == 0) return decode(argc, argv);
    fprintf(stderr, "usage: qext enc|dec ...\n");
    return 2;
}
