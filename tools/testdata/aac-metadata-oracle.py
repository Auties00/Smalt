#!/usr/bin/env python3
"""Writes the oracle files of smalt-mpeg's AacMetadataTest: AAC streams with downmix, dynamic range control and
loudness metadata, and the Fraunhofer FDK AAC decoder's decodes of them.

1. Streams the FDK AAC encoder writes from synthetic signals, with the metadata of its AACENC_MetaData setup (the
   MPEG-4 ancillary data of ETSI TS 101 154 with the downmixing levels and their extension, dynamic_range_info and
   the heavy compression value), as <out>/<name>.raw (the AudioSpecificConfig followed by the access units) and
   <out>/<name>.meta (their sizes, in the form of libxaac's test applications), decoded by the FDK AAC decoder into
   <out>/<name>.<variant>.wav.
2. With --smalt DIR: the streams of Smalt's encoder that the test pins, <DIR>/<name>.raw and .meta, decoded by the FDK AAC decoder into <out>/<name>.<variant>.wav.

Every decode runs with the PCM limiter off and the concealment by noise substitution (the default energy
interpolation delays the output by a frame), and each variant sets the decoder parameters SMALT_DECODES and
FDK_STREAMS list (AAC_PCM_MAX_OUTPUT_CHANNELS for a downmix, AAC_DRC_REFERENCE_LEVEL, the boost and attenuation
factors, AAC_DRC_HEAVY_COMPRESSION, AAC_UNIDRC_SET_EFFECT, AAC_METADATA_PROFILE). FDK AAC 2.0.3 applies no MPEG-D DRC
of an AAC stream (it ignores the uniDrc() payloads of fill elements, whatever their extension type), so this script
writes no oracle for them. On Windows the FDK library is the
binary DLL of the MSYS2 package mingw-w64-ucrt-x86_64-fdk-aac 2.0.3-1 (pinned by SHA-256 in fdk.py),
downloaded unless --fdk names a library; elsewhere --fdk names the system's libfdk-aac. The library is driven
through its public API as a black box. The outputs are then added to the hosted test data with
"testdata.py add mpeg-audio FILE SOURCE".

    python -I tools/testdata/aac-metadata-oracle.py <work directory> <out> [--fdk library] [--smalt DIR]
"""
import ctypes
import math
import os
import shutil
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import fdk as fdklib  # noqa: E402

# AACDEC_PARAM values of aacdecoder_lib.h
LIMITER = 0x0004
CONCEAL = 0x0100
MIN_CHANNELS = 0x0011
MAX_CHANNELS = 0x0012
METADATA_PROFILE = 0x0020
BOOST = 0x0200
ATTENUATION = 0x0201
REFERENCE_LEVEL = 0x0202
HEAVY = 0x0203
EFFECT = 0x0206

# the decoder settings of each variant: no normalization and no compression unless the variant asks for them
PLAIN = {REFERENCE_LEVEL: -1, EFFECT: -1}
VARIANTS = {
    'plain': PLAIN,
    'stereo': {**PLAIN, MAX_CHANNELS: 2, MIN_CHANNELS: 2, METADATA_PROFILE: 0},
    'mono': {**PLAIN, MAX_CHANNELS: 1, MIN_CHANNELS: 1, METADATA_PROFILE: 0},
    'light': {REFERENCE_LEVEL: 80, BOOST: 127, ATTENUATION: 127, EFFECT: -1},
    'heavy': {REFERENCE_LEVEL: 80, HEAVY: 1, EFFECT: -1},
    'norm96': {REFERENCE_LEVEL: 96, BOOST: 0, ATTENUATION: 0, EFFECT: 0},
}

# CHANNEL_MODE values of FDK_audio.h and the channels of each, in WAVE order
MODES = {3: 3, 4: 4, 5: 5, 6: 6, 7: 8, 11: 7, 12: 8, 2: 2}


def ext(a=None, b=None, gain5=None, gain2=None, lfe=None):
    """The ExtMetaData of AACENC_MetaData: the levels A and B, the global gains in dB and the LFE level index."""
    return (1, int(a is not None), a or 0, b or 0, int(gain5 is not None or gain2 is not None),
            int((gain5 or 0) * 65536), int((gain2 or 0) * 65536), int(lfe is not None), lfe or 0)


# name: (channel mode, bitrate, metadata mode, AACENC_MetaData fields or None, variants)
FDK_STREAMS = {
    'aacmeta-fdk-51-default': (6, 320000, 0, None, ('stereo', 'mono')),
    'aacmeta-fdk-51-dvb': (6, 320000, 3, dict(dmx=(1, 3)), ('stereo', 'mono')),
    'aacmeta-fdk-51-dvbext': (6, 320000, 3, dict(dmx=(2, 4), ext=ext(gain5=-3, gain2=-6, lfe=4)),
                              ('stereo', 'mono')),
    'aacmeta-fdk-50-dvb': (5, 288000, 3, dict(dmx=(4, 1)), ('stereo',)),
    'aacmeta-fdk-30-dvb': (3, 192000, 3, dict(dmx=(4, 4)), ('stereo',)),
    'aacmeta-fdk-31-dvb': (4, 256000, 3, dict(dmx=(4, 4)), ('stereo',)),
    'aacmeta-fdk-61-dvbext': (11, 384000, 3, dict(dmx=(1, 2), ext=ext(a=2, b=4)), ('stereo',)),
    'aacmeta-fdk-71back-dvbext': (12, 448000, 3, dict(dmx=(2, 2), ext=ext(a=2, b=4, gain5=-6, gain2=-3)),
                                  ('stereo', 'mono')),
    'aacmeta-fdk-71front-dvbext': (7, 448000, 3, dict(dmx=(2, 2), ext=ext(a=1, b=3)), ('stereo',)),
    'aacmeta-fdk-71front': (7, 448000, 0, None, ('stereo',)),
    'aacmeta-fdk-20-drc': (2, 128000, 2, dict(drc=(1, 1), ref=-20), ('plain', 'light', 'heavy', 'norm96')),
}

# name: variants of the streams --smalt names
SMALT_DECODES = {
    'aacmeta-smalt-51-metadata': ('plain', 'stereo', 'light', 'heavy', 'norm96'),
    'aacmeta-smalt-he-loudness': ('plain', 'norm96'),
}


class Fdk:
    """The FDK AAC library through its public API."""

    class Ext(ctypes.Structure):
        _fields_ = [('extAncDataEnable', ctypes.c_ubyte), ('extDownmixLevelEnable', ctypes.c_ubyte),
                    ('extDownmixLevel_A', ctypes.c_ubyte), ('extDownmixLevel_B', ctypes.c_ubyte),
                    ('dmxGainEnable', ctypes.c_ubyte), ('dmxGain5', ctypes.c_int), ('dmxGain2', ctypes.c_int),
                    ('lfeDmxEnable', ctypes.c_ubyte), ('lfeDmxLevel', ctypes.c_ubyte)]

    class Meta(ctypes.Structure):
        pass

    Meta._fields_ = [('drc_profile', ctypes.c_int), ('comp_profile', ctypes.c_int),
                     ('drc_TargetRefLevel', ctypes.c_int), ('comp_TargetRefLevel', ctypes.c_int),
                     ('prog_ref_level_present', ctypes.c_int), ('prog_ref_level', ctypes.c_int),
                     ('PCE_mixdown_idx_present', ctypes.c_ubyte), ('ETSI_DmxLvl_present', ctypes.c_ubyte),
                     ('centerMixLevel', ctypes.c_byte), ('surroundMixLevel', ctypes.c_byte),
                     ('dolbySurroundMode', ctypes.c_ubyte), ('drcPresentationMode', ctypes.c_ubyte),
                     ('ExtMetaData', Ext)]

    def __init__(self, library):
        if os.name == 'nt':
            os.add_dll_directory(os.path.dirname(os.path.abspath(library)))
            gcc = shutil.which('gcc')
            if gcc:
                os.add_dll_directory(os.path.dirname(gcc))
        self.base = fdklib.Fdk(library)
        self.lib = self.base.lib

    def decode(self, config, units, params, target):
        """Decodes raw access units into a 16-bit WAV file with the PCM limiter off and the given parameters."""
        lib = self.lib
        handle = lib.aacDecoder_Open(0, 1)
        lib.aacDecoder_SetParam(handle, LIMITER, 0)
        lib.aacDecoder_SetParam(handle, CONCEAL, 1)
        for param, value in params.items():
            error = lib.aacDecoder_SetParam(handle, param, value)
            if error:
                raise SystemExit('aacDecoder_SetParam 0x%x = %d failed: 0x%x' % (param, value, error))
        error = lib.aacDecoder_ConfigRaw(handle, (ctypes.c_char_p * 1)(config), (ctypes.c_uint * 1)(len(config)))
        if error:
            raise SystemExit('aacDecoder_ConfigRaw failed: 0x%x' % error)
        pcm = (ctypes.c_short * (8 * 4096))()
        out = bytearray()
        rate = channels = 0
        for index, unit in enumerate(units):
            valid = ctypes.c_uint(len(unit))
            lib.aacDecoder_Fill(handle, (ctypes.c_char_p * 1)(unit), (ctypes.c_uint * 1)(len(unit)),
                                ctypes.byref(valid))
            error = lib.aacDecoder_DecodeFrame(handle, pcm, len(pcm), 0)
            if error:
                raise SystemExit('%s: unit %d does not decode: 0x%x' % (target, index, error))
            rate, size, channels = lib.aacDecoder_GetStreamInfo(handle).contents[:3]
            out += bytes(memoryview(pcm).cast('B')[:size * channels * 2])
        lib.aacDecoder_Close(handle)
        with open(target, 'wb') as wav:
            wav.write(b'RIFF' + struct.pack('<I', 36 + len(out)) + b'WAVEfmt ')
            wav.write(struct.pack('<IHHIIHH', 16, 1, channels, rate, rate * channels * 2, channels * 2, 16))
            wav.write(b'data' + struct.pack('<I', len(out)) + out)
        print('wrote', target)

    def encode(self, planes, rate, bitrate, mode, metadata_mode, fields):
        """Encodes AAC LC into raw access units with the metadata of an AACENC_MetaData setup."""
        lib = self.lib
        channels = len(planes)
        pcm = bytearray()
        for n in range(len(planes[0])):
            for plane in planes:
                pcm += struct.pack('<h', max(-32768, min(32767, int(round(plane[n] * 32767)))))
        meta = None
        if fields is not None:
            center, surround = fields.get('dmx', (0, 0))
            drc, comp = fields.get('drc', (256, 256))
            ref = fields.get('ref')
            meta = Fdk.Meta(drc, comp, 0, 0, int(ref is not None), int((ref or 0) * 65536), 0,
                            int('dmx' in fields), center, surround, 0, 0, Fdk.Ext(*fields.get('ext', (0,) * 9)))
        handle = ctypes.c_void_p()
        if lib.aacEncOpen(ctypes.byref(handle), 0, channels):
            raise SystemExit('aacEncOpen failed')
        for param, value in ((0x0100, 2), (0x0103, rate), (0x0106, mode), (0x0107, 1), (0x0101, bitrate),
                             (0x0300, 0), (0x0600, metadata_mode)):
            error = lib.aacEncoder_SetParam(handle, param, value)
            if error:
                raise SystemExit('aacEncoder_SetParam 0x%x = %d failed: 0x%x' % (param, value, error))
        if lib.aacEncEncode(handle, None, None, None, None):
            raise SystemExit('aacEncEncode initialization failed')
        info = fdklib.Fdk.Info()
        lib.aacEncInfo(handle, ctypes.byref(info))
        config = bytes(info.confBuf[:info.confSize])
        step = info.frameLength * channels * 2
        out = (ctypes.c_ubyte * 65536)()
        units = []
        position = 0
        BufDesc, InArgs, OutArgs = fdklib.Fdk.BufDesc, fdklib.Fdk.InArgs, fdklib.Fdk.OutArgs
        while True:
            chunk = bytes(pcm[position:position + step])
            position += step
            buffer = ctypes.create_string_buffer(chunk, max(len(chunk), 2))
            if meta is not None:
                source = BufDesc(2, (ctypes.c_void_p * 2)(ctypes.cast(buffer, ctypes.c_void_p),
                                                          ctypes.cast(ctypes.pointer(meta), ctypes.c_void_p)),
                                 (ctypes.c_int * 2)(0, 2), (ctypes.c_int * 2)(len(chunk), ctypes.sizeof(meta)),
                                 (ctypes.c_int * 2)(2, ctypes.sizeof(meta)))
            else:
                source = BufDesc(1, (ctypes.c_void_p * 1)(ctypes.cast(buffer, ctypes.c_void_p)),
                                 (ctypes.c_int * 1)(0), (ctypes.c_int * 1)(len(chunk)), (ctypes.c_int * 1)(2))
            sink = BufDesc(1, (ctypes.c_void_p * 1)(ctypes.cast(out, ctypes.c_void_p)), (ctypes.c_int * 1)(3),
                           (ctypes.c_int * 1)(len(out)), (ctypes.c_int * 1)(1))
            arguments = InArgs(len(chunk) // 2 if chunk else -1, 0)
            results = OutArgs()
            error = lib.aacEncEncode(handle, ctypes.byref(source), ctypes.byref(sink), ctypes.byref(arguments),
                                     ctypes.byref(results))
            if error == 0x80:
                break
            if error:
                raise SystemExit('aacEncEncode failed: 0x%x' % error)
            if results.numOutBytes:
                units.append(bytes(out[:results.numOutBytes]))
            elif not chunk:
                break
        lib.aacEncClose(ctypes.byref(handle))
        return config, units


def signal(channels, rate=48000, seconds=3):
    """One tone per channel at a level that steps every half second through loud and quiet passages."""
    levels = (0.4, 0.02, 0.15, 0.004, 0.3, 0.05)
    frequencies = (440, 660, 880, 110, 1320, 1760, 2200, 2640)
    planes = []
    for channel in range(channels):
        frequency = frequencies[channel]
        plane = []
        for n in range(rate * seconds):
            level = levels[(n * 2 // rate + channel) % len(levels)]
            plane.append(level * math.sin(2 * math.pi * frequency * n / rate))
        planes.append(plane)
    return planes


def main():
    arguments = sys.argv[1:]
    if len(arguments) < 2 or arguments[0].startswith('-') or arguments[1].startswith('-'):
        raise SystemExit(__doc__)
    work = os.path.abspath(arguments[0])
    out = os.path.abspath(arguments[1])
    os.makedirs(out, exist_ok=True)
    named = arguments[arguments.index('--fdk') + 1] if '--fdk' in arguments else None
    fdk = Fdk(fdklib.fdk_library(work, named))
    for name, (mode, bitrate, metadata_mode, fields, variants) in FDK_STREAMS.items():
        config, units = fdk.encode(signal(MODES[mode]), 48000, bitrate, mode, metadata_mode, fields)
        fdklib.write_raw(out, name, config, units, 48000)
        for variant in variants:
            fdk.decode(config, units, VARIANTS[variant], os.path.join(out, name + '.' + variant + '.wav'))
    if '--smalt' in arguments:
        directory = os.path.abspath(arguments[arguments.index('--smalt') + 1])
        for name, variants in SMALT_DECODES.items():
            config, units = fdklib.read_raw(os.path.join(directory, name + '.raw'),
                                                    os.path.join(directory, name + '.meta'))
            for variant in variants:
                fdk.decode(config, units, VARIANTS[variant], os.path.join(out, name + '.' + variant + '.wav'))


if __name__ == '__main__':
    main()
