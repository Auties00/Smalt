"""Writes the reference loudspeaker gains of E-AC-3 audio objects (ac3-objects-ear-gains.txt).

Each case is the metadata of one dynamic object of ETSI TS 103 420 (standard precision position codes, distance,
size, channel lock, zone constraints and elevation flag), converted to the Audio Definition Model as Annex B of
that specification describes (x and y clamped to [0, 1] and scaled to [-1, 1] with y flipped, z clamped to [0, 1],
channel lock with maxDistance 0.4, the zones of table B.19) and rendered by the EBU ADM Renderer (EAR, the reference
implementation of Recommendation ITU-R BS.2127, BSD-3-Clause-Clear) onto BS.2051 layouts. Run with EAR 2.1.0
installed (pip install ear==2.1.0):

    python ear-gains.py OUT.txt

Every line holds: layout, x bits (0-62), y bits (0-62), signed z bits (-15-15), distance factor (0 inside the room,
inf at infinity), width, depth, height, channel lock (0/1), zone constraints index (0-5), elevation flag (0/1), then
the gain of every channel of the layout in BS.2051 order, LFE channels included (always 0).
"""
import math
import random
import sys

import numpy as np
from ear.core import bs2051
from ear.core.metadata_input import ExtraData, ObjectTypeMetadata
from ear.core.objectbased.gain_calc import GainCalc
from ear.fileio.adm.elements import AudioBlockFormatObjects, CartesianZone, ChannelLock, ObjectCartesianPosition

LAYOUTS = ['0+2+0', '0+5+0', '2+5+0', '4+5+0', '4+5+1', '0+7+0', '4+7+0', '9+10+3']

# table B.19
ZONES = {
    'ZM1': (-1, 1, -1, -0.41934, -0.49900, 0.49900),
    'ZM2_Left': (-1, -0.75806, -0.41934, 0.83871, -0.49900, 0.49900),
    'ZM2_Right': (0.75806, 1, -0.41934, 0.83871, -0.49900, 0.49900),
    'ZM3_ScreenLeft': (-1, -0.16129, 0.5, 1, -0.49900, 0.49900),
    'ZM3_SideLeft': (-1, -0.51611, -0.70700, 0.49999, -0.49900, 0.49900),
    'ZM3_ScreenRight': (0.16129, 1, 0.5, 1, -0.49900, 0.49900),
    'ZM3_SideRight': (0.5611, 1, -0.70700, 0.49999, -0.49900, 0.49900),
    'ZM4': (-1, 1, -1, 0.83871, -0.49900, 0.49900),
    'ZM5': (-1, 1, 0.5, 1, -0.49900, 0.49900),
    'ZU': (-1, 1, -1, 1, 0.49950, 1),
    'ZB': (-1, 1, -1, 1, -1, -0.49950),
}

# table B.18, by zone_constraints_idx
CONSTRAINTS = [[], ['ZM1'], ['ZM2_Left', 'ZM2_Right'],
               ['ZM3_ScreenLeft', 'ZM3_SideLeft', 'ZM3_ScreenRight', 'ZM3_SideRight'], ['ZM4'], ['ZM5']]


def room_position(xb, yb, zb, distance):
    """Clause 5.2.1.2: the coded position, projected outside the room for a specified distance."""
    x, y, z = xb / 62.0, yb / 62.0, zb / 15.0
    if distance == 0:
        return x, y, z
    d = (x - 0.5, y - 0.5, z)
    t = math.inf
    for origin, delta, low, high in ((0.5, d[0], 0, 1), (0.5, d[1], 0, 1), (0, d[2], -1, 1)):
        if delta > 0:
            t = min(t, (high - origin) / delta)
        elif delta < 0:
            t = min(t, (low - origin) / delta)
    if math.isinf(t):
        return x, y, z
    factor = 1.0 if math.isinf(distance) else distance
    return 0.5 + factor * t * d[0], 0.5 + factor * t * d[1], factor * t * d[2]


def clamp(value, low, high):
    return max(low, min(high, value))


def case_gains(calc, xb, yb, zb, distance, width, depth, height, lock, zone, elevation):
    px, py, pz = room_position(xb, yb, zb, distance)
    position = ObjectCartesianPosition(X=2 * (clamp(px, 0, 1) - 0.5), Y=2 * (0.5 - clamp(py, 0, 1)),
                                       Z=float(clamp(pz, 0, 1)))
    names = list(CONSTRAINTS[zone]) + ([] if elevation else ['ZU', 'ZB'])
    zones = [CartesianZone(minX=float(ZONES[n][0]), maxX=float(ZONES[n][1]), minY=float(ZONES[n][2]),
                           maxY=float(ZONES[n][3]), minZ=float(ZONES[n][4]), maxZ=float(ZONES[n][5])) for n in names]
    block = AudioBlockFormatObjects(position=position, cartesian=True, width=width, depth=depth, height=height,
                                    channelLock=ChannelLock(maxDistance=0.4) if lock else None,
                                    zoneExclusion=zones)
    return calc.render(ObjectTypeMetadata(block_format=block, extra_data=ExtraData())).direct


def cases():
    fixed = [(0, 0, 0), (62, 0, 0), (31, 0, 0), (0, 62, 0), (62, 62, 0), (31, 31, 15), (0, 31, 0), (62, 31, 15),
             (10, 5, 0), (50, 40, 7), (31, 62, -15), (20, 20, -8)]
    for xb, yb, zb in fixed:
        yield xb, yb, zb, 0, 0.0, 0.0, 0.0, 0, 0, 1
    rnd = random.Random(103420)
    for _ in range(120):
        xb, yb, zb = rnd.randint(0, 62), rnd.randint(0, 62), rnd.randint(-15, 15)
        distance = rnd.choice([0, 0, 0, 1.6, 5.0, math.inf])
        sized = rnd.random() < 0.4
        width = rnd.randint(0, 31) / 31.0 if sized else 0.0
        depth = rnd.randint(0, 31) / 31.0 if sized else 0.0
        height = rnd.randint(0, 31) / 31.0 if sized else 0.0
        lock = 1 if rnd.random() < 0.2 else 0
        zone = rnd.choice([0, 0, 0, 1, 2, 3, 4, 5])
        elevation = 0 if rnd.random() < 0.2 else 1
        yield xb, yb, zb, distance, width, depth, height, lock, zone, elevation


def main(path):
    with open(path, 'w', newline='\n') as out:
        out.write('# layout xbits ybits zbits distance width depth height lock zone elevation gains...\n')
        for name in LAYOUTS:
            layout = bs2051.get_layout(name)
            calc = GainCalc(layout)
            out.write('# %s %s\n' % (name, ' '.join(layout.channel_names)))
            for case in cases():
                gains = case_gains(calc, *case)
                xb, yb, zb, distance, width, depth, height, lock, zone, elevation = case
                fields = [name, str(xb), str(yb), str(zb), 'inf' if math.isinf(distance) else repr(distance),
                          repr(width), repr(depth), repr(height), str(lock), str(zone), str(elevation)]
                fields += ['%.9f' % g for g in np.asarray(gains)]
                out.write(' '.join(fields) + '\n')


if __name__ == '__main__':
    main(sys.argv[1])
