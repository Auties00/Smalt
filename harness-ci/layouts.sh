# What Core Audio says of the channel layouts of CAF files: the order of every tag, afinfo on a file of each, and the SDK's header
mkdir -p harness-out/caf; cd harness-out || exit 1
cat > caf.py <<'P'
import struct
for line in open('tags.txt'):
    tag, channels = map(int, line.split()[:2])
    if not channels:
        continue
    data = b''.join(struct.pack('>h', 1000 * (at % channels + 1)) for at in range(480 * channels))
    layout = struct.pack('>III', tag << 16 | channels, 0, 0)
    open(f'caf/tag{tag}.caf', 'wb').write(b'caff' + struct.pack('>HH', 1, 0) + b'desc' + struct.pack('>qd', 32, 48000.0) + b'lpcm'
        + struct.pack('>IIIII', 0, 2 * channels, 1, channels, 16) + b'chan' + struct.pack('>q', len(layout)) + layout + b'data'
        + struct.pack('>qI', 4 + len(data), 0) + data)
P
cat > layouts.c <<'C'
#include <AudioToolbox/AudioToolbox.h>
#include <stdio.h>
#include <stdlib.h>
int main(void) {
    for (UInt32 tag = 100; tag < 256; tag++) for (UInt32 channels = 1; channels <= 24; channels++) {
        UInt32 whole = tag << 16 | channels, size = 0;
        if (AudioFormatGetPropertyInfo(kAudioFormatProperty_ChannelLayoutForTag, sizeof whole, &whole, &size) || !size) continue;
        AudioChannelLayout *layout = calloc(1, size);
        if (!AudioFormatGetProperty(kAudioFormatProperty_ChannelLayoutForTag, sizeof whole, &whole, &size, layout)) {
            printf("%u %u", tag, channels);
            for (UInt32 at = 0; at < layout->mNumberChannelDescriptions; at++) printf(" %u", layout->mChannelDescriptions[at].mChannelLabel);
            printf("\n");
        }
        free(layout);
    }
}
C
clang -framework AudioToolbox layouts.c -o layouts && ./layouts > tags.txt; cat tags.txt
python3 caf.py
for file in caf/*.caf; do echo "== $file"; afinfo "$file" | grep -i -A3 'layout\|error'; done > afinfo.txt 2>&1
H=$(xcrun --show-sdk-path)/System/Library/Frameworks/CoreAudioTypes.framework/Headers/CoreAudioBaseTypes.h
# the tags and labels with the comments that say their order, not the whole header
grep -n 'kAudioChannelLayoutTag_\|kAudioChannelLabel_' "$H" > tags-of-header.txt; grep -n -A3 'kAudioChannelLayoutTag_MPEG_7_1_[AB]\|_Logic_\|_Ogg_\|_Atmos_\|_CICP_\|_WAVE_' "$H" > order-of-header.txt
rm layouts; sw_vers > machine.txt; wc -l *.txt
