#!/usr/bin/env python3
"""Writes the GeoTIFF reference of smalt-image's TiffGeoTiffTest: the georeferencing that tifffile reads from
each GDAL GeoTIFF vector, one JSON object per vector.

For each file the reference holds the key directory version, the ModelPixelScaleTag, ModelTiepointTag and
ModelTransformationTag values, and every GeoKey by id with its value: short integers ("shorts"), doubles
("doubles") or text ("text"), as tifffile's TiffPage.geotiff_tags decodes them (tifffile is BSD-3-Clause; it is
used as a black-box reader). Values are written exactly (doubles as their repr), so the test compares them
without tolerance.

Made with Python 3.14, tifffile 2026.10.15 and numpy 2.

    python -I tools/testdata/tiff-geotiff/make-references.py <output.json> <vector.tif>...
"""
import enum
import json
import os
import sys

import tifffile

MODEL_TAGS = {'ModelPixelScale': 'pixelScale', 'ModelTiepoint': 'tiePoints', 'ModelTransformation': 'transformation'}
VERSION = ('KeyDirectoryVersion', 'KeyRevision', 'KeyRevisionMinor')


def key_id(name):
    if isinstance(name, int):
        return name
    return int(tifffile.TIFF.GEO_KEYS[name])


def value(raw):
    if isinstance(raw, str):
        return {'text': raw}
    if isinstance(raw, (tuple, list)):
        items = list(raw)
    else:
        items = [raw]
    if all(isinstance(item, (int, enum.IntEnum)) and not isinstance(item, bool) for item in items):
        return {'shorts': [int(item) for item in items]}
    return {'doubles': [float(item) for item in items]}


def flatten(raw):
    if hasattr(raw, 'flatten'):
        raw = raw.flatten().tolist()
    for item in raw:
        if isinstance(item, (tuple, list)):
            yield from flatten(item)
        else:
            yield item


def reference(path):
    with tifffile.TiffFile(path) as tif:
        tags = tif.pages[0].geotiff_tags
    result = {'version': [int(tags.get(name, 0)) for name in VERSION], 'pixelScale': None, 'tiePoints': [],
              'transformation': None, 'keys': {}}
    for name, raw in tags.items():
        if name in VERSION:
            continue
        if name in MODEL_TAGS:
            result[MODEL_TAGS[name]] = [float(v) for v in flatten(raw)]
            continue
        result['keys'][str(key_id(name))] = value(raw)
    return result


def main():
    output = sys.argv[1]
    references = {}
    for path in sys.argv[2:]:
        references[os.path.basename(path)] = reference(path)
    with open(output, 'w', encoding='utf-8', newline='\n') as out:
        json.dump(references, out, indent=1, sort_keys=True)
        out.write('\n')


if __name__ == '__main__':
    main()
