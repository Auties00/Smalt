"""The Fraunhofer FDK AAC library, driven through its public API as a black box, for the oracle scripts of this
directory (aac-metadata-oracle.py), and the .raw/.meta stream form of libxaac's test applications.

On Windows the library is the binary DLL of the MSYS2 package mingw-w64-ucrt-x86_64-fdk-aac 2.0.3-1 (pinned by
SHA-256), downloaded unless a library is named; elsewhere the caller names the system's libfdk-aac.
"""
import ctypes
import hashlib
import os
import shutil
import tarfile
import urllib.request

FDK_URL = 'https://repo.msys2.org/mingw/ucrt64/mingw-w64-ucrt-x86_64-fdk-aac-2.0.3-1-any.pkg.tar.zst'
FDK_SHA256 = 'e08846148086d898d4affa0303a3fcccd0dc97017487017e4cb18dab95a10150'


def fetch(url, target, expected):
    if not os.path.exists(target):
        urllib.request.urlretrieve(url, target)
    digest = hashlib.sha256(open(target, 'rb').read()).hexdigest()
    if digest != expected:
        raise SystemExit(target + ' has SHA-256 ' + digest + ', expected ' + expected)


def write_raw(directory, name, config, units, rate):
    """Writes an AudioSpecificConfig and its access units as <name>.raw and their sizes as <name>.meta."""
    raw = os.path.join(directory, name + '.raw')
    meta = os.path.join(directory, name + '.meta')
    with open(raw, 'wb') as out:
        out.write(config)
        for unit in units:
            out.write(unit)
    with open(meta, 'w', newline='\n') as out:
        out.write('-dec_info_init:%d\n-g_track_count:1\n-ia_mp4_stsz_entries:%d\n' % (len(config), len(units)))
        if rate:
            out.write('-media_time_scale:%d\n' % rate)
        for unit in units:
            out.write('-ia_mp4_stsz_size:%d\n' % len(unit))
    return raw, meta


def read_raw(raw, meta):
    """Reads the AudioSpecificConfig and the access units of a .raw/.meta pair."""
    data = open(raw, 'rb').read()
    config_length = 0
    sizes = []
    for line in open(meta):
        key, _, value = line.strip().partition(':')
        if key == '-dec_info_init':
            config_length = int(value)
        elif key == '-ia_mp4_stsz_size':
            sizes.append(int(value))
    units = []
    position = config_length
    for size in sizes:
        units.append(data[position:position + size])
        position += size
    return data[:config_length], units


class Fdk:
    """The FDK AAC library through its public API."""

    class BufDesc(ctypes.Structure):
        _fields_ = [('numBufs', ctypes.c_int), ('bufs', ctypes.POINTER(ctypes.c_void_p)),
                    ('bufferIdentifiers', ctypes.POINTER(ctypes.c_int)), ('bufSizes', ctypes.POINTER(ctypes.c_int)),
                    ('bufElSizes', ctypes.POINTER(ctypes.c_int))]

    class InArgs(ctypes.Structure):
        _fields_ = [('numInSamples', ctypes.c_int), ('numAncBytes', ctypes.c_int)]

    class OutArgs(ctypes.Structure):
        _fields_ = [('numOutBytes', ctypes.c_int), ('numInSamples', ctypes.c_int), ('numAncBytes', ctypes.c_int),
                    ('bitResState', ctypes.c_int)]

    class Info(ctypes.Structure):
        _fields_ = [('maxOutBufBytes', ctypes.c_uint), ('maxAncBytes', ctypes.c_uint),
                    ('inBufFillLevel', ctypes.c_uint), ('inputChannels', ctypes.c_uint),
                    ('frameLength', ctypes.c_uint), ('nDelay', ctypes.c_uint), ('nDelayCore', ctypes.c_uint),
                    ('confBuf', ctypes.c_ubyte * 64), ('confSize', ctypes.c_uint)]

    def __init__(self, library):
        if os.name == 'nt':
            os.add_dll_directory(os.path.dirname(os.path.abspath(library)))
            gcc = shutil.which('gcc')
            if gcc:
                os.add_dll_directory(os.path.dirname(gcc))
        self.lib = ctypes.CDLL(library)
        self.lib.aacDecoder_Open.restype = ctypes.c_void_p
        self.lib.aacDecoder_Open.argtypes = [ctypes.c_int, ctypes.c_uint]
        self.lib.aacDecoder_ConfigRaw.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_char_p),
                                                  ctypes.POINTER(ctypes.c_uint)]
        self.lib.aacDecoder_Fill.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_char_p),
                                             ctypes.POINTER(ctypes.c_uint), ctypes.POINTER(ctypes.c_uint)]
        self.lib.aacDecoder_DecodeFrame.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_short), ctypes.c_int,
                                                    ctypes.c_uint]
        self.lib.aacDecoder_GetStreamInfo.restype = ctypes.POINTER(ctypes.c_int * 3)
        self.lib.aacDecoder_GetStreamInfo.argtypes = [ctypes.c_void_p]
        self.lib.aacDecoder_SetParam.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int]
        self.lib.aacDecoder_Close.argtypes = [ctypes.c_void_p]


def fdk_library(work, named):
    """Returns the FDK AAC library: the named one, or on Windows the pinned MSYS2 DLL downloaded into work."""
    if named:
        return named
    if os.name != 'nt':
        raise SystemExit('--fdk needs the path of libfdk-aac outside Windows')
    download = os.path.join(work, 'download')
    os.makedirs(download, exist_ok=True)
    package = os.path.join(download, os.path.basename(FDK_URL))
    fetch(FDK_URL, package, FDK_SHA256)
    extracted = os.path.join(download, 'fdk-aac')
    library = os.path.join(extracted, 'ucrt64', 'bin', 'libfdk-aac-2.dll')
    if not os.path.exists(library):
        with tarfile.open(package, 'r:zst') as archive:
            archive.extractall(extracted, filter='data')
    return library
