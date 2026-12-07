#!/usr/bin/env python3
"""Writes the SCTE 27 subtitle transport stream that smalt-core's Scte27Test reads, and its reference cues.

Everything is synthetic and written from ANSI/SCTE 27 2016 (R2021) and ISO/IEC 13818-1 alone; nothing is read or
downloaded. The transport stream holds one program with two streams: a private data PES stream (stream_type 0x06,
PID 0x100, which carries the PCR) whose PES packets, one every 500 ms, only give the program a timeline, and an SCTE 27
subtitle stream (stream_type 0x82, PID 0x101, with an ISO 639 language descriptor "eng") whose subtitle_message()s
cover what a decoder must handle:

  * a plain bitmap, then a cumulative one on other lines with a framed background (half transparent frame color) and
    a 2-pixel outline, which stays after the first one's out-cue time;
  * a message segmented over at least three sections (clause 5.6) with pre_clear_display, a drop shadow and a large noisy
    bitmap, placed after the 32 least significant bits of the 90 kHz clock wrap (the program starts 3 s before), so
    its display_in_PTS is smaller than the earlier ones;
  * an immediate message (720x576, shown when it arrives, after a PES packet of the private stream);
  * a 1920x1080 message cumulative with nothing;
  * a message of a reserved display standard and a message whose CRC_32 is wrong, which a decoder skips.

The reference is what a decoder shows, as the specification describes it and as smalt-core documents its choices
where the specification leaves them open (the colors: the 5-bit components are the high bits of limited-range 8-bit
Y'CbCr, BT.601 for standard definition and BT.709 for high definition; the outline: every pixel within the thickness
of a set pixel in Euclidean distance; a cumulative message erases the earlier pictures on its lines). It is a TSV, one
line per picture of each cue: cue number, start and end in microseconds from the first PES timestamp of the program,
canvas width and height, picture column, row, width and height, and the RGBA pixels, zlib-compressed and in base64.

    python -I tools/testdata/scte27/make-scte27.py <output.ts> <output.tsv>
    python -I tools/testdata/testdata.py add containers <output.ts> "generated: tools/testdata/scte27/make-scte27.py"
    python -I tools/testdata/testdata.py add containers <output.tsv> "generated: tools/testdata/scte27/make-scte27.py"
"""
import base64
import math
import random
import sys
import zlib

PACKET = 188
PRIVATE_PID = 0x100
SUBTITLE_PID = 0x101
PMT_PID = 0x1000
START = (1 << 32) - 3 * 90000  # the first PES timestamp: 3 s before the low 32 bits of the clock wrap
SECOND = 90000


def crc32_mpeg(data):
    """The CRC_32 of ISO/IEC 13818-1 Annex A: polynomial 0x04C11DB7, initial value 0xFFFFFFFF, no reflection."""
    crc = 0xFFFFFFFF
    for byte in data:
        crc ^= byte << 24
        for _ in range(8):
            crc = ((crc << 1) ^ 0x04C11DB7) if crc & 0x80000000 else crc << 1
            crc &= 0xFFFFFFFF
    return crc


class Writer:
    """Writes transport stream packets, keeping each PID's continuity counter."""

    def __init__(self):
        self.out = bytearray()
        self.counters = {}

    def packet(self, pid, payload, start, pcr=None):
        """Writes one packet; an adaptation field carries the PCR and the stuffing of a short payload."""
        assert len(payload) <= PACKET - 4
        counter = self.counters.get(pid, 0)
        self.counters[pid] = (counter + 1) & 15
        header = bytes([0x47, (0x40 if start else 0) | pid >> 8, pid & 0xFF])
        fields = b''
        if pcr is not None:
            base = pcr & ((1 << 33) - 1)
            fields = bytes([0x10, base >> 25 & 0xFF, base >> 17 & 0xFF, base >> 9 & 0xFF, base >> 1 & 0xFF,
                            (base & 1) << 7 | 0x7E, 0])
        if not fields and len(payload) == PACKET - 4:
            self.out += header + bytes([0x10 | counter]) + payload
            return
        length = PACKET - 4 - 1 - len(payload)
        assert length >= len(fields), 'the payload leaves no room for the adaptation field'
        if length == 0:
            adaptation = bytes([0])
        else:
            flags = fields if fields else bytes([0])
            adaptation = bytes([length]) + flags + b'\xff' * (length - len(flags))
        self.out += header + bytes([0x30 | counter]) + adaptation + payload

    def sections(self, pid, data):
        """Writes sections that start in the first packet, a pointer_field of zero, 0xFF stuffing after them."""
        first = True
        position = 0
        while position < len(data) or first:
            room = PACKET - 4 - (1 if first else 0)
            chunk = data[position:position + room]
            position += len(chunk)
            payload = (b'\x00' if first else b'') + chunk
            if len(payload) < PACKET - 4:
                payload += b'\xff' * (PACKET - 4 - len(payload))
            self.packet(pid, payload, first)
            first = False

    def pes(self, pid, pts, data, pcr):
        """Writes a PES packet of private_stream_1 with a presentation timestamp, in one transport packet."""
        optional = bytes([0x80, 0x80, 5]) + timestamp(0x21, pts)
        length = len(optional) + len(data)
        self.packet(pid, bytes([0, 0, 1, 0xBD, length >> 8, length & 0xFF]) + optional + data, True, pcr)


def timestamp(prefix, value):
    value &= (1 << 33) - 1
    return bytes([prefix | (value >> 29 & 0x0E) | 1, value >> 22 & 0xFF, (value >> 14 & 0xFE) | 1,
                  value >> 7 & 0xFF, (value << 1 & 0xFE) | 1])


def pat():
    body = bytes([0, 1, 0xC1, 0, 0, 0, 1, 0xE0 | PMT_PID >> 8, PMT_PID & 0xFF])
    section = bytes([0x00, 0xB0, len(body) + 4]) + body
    return section + crc32_mpeg(section).to_bytes(4, 'big')


def pmt():
    language = bytes([0x0A, 4]) + b'eng' + b'\x00'
    streams = (bytes([0x06, 0xE0 | PRIVATE_PID >> 8, PRIVATE_PID & 0xFF, 0xF0, 0])
               + bytes([0x82, 0xE0 | SUBTITLE_PID >> 8, SUBTITLE_PID & 0xFF, 0xF0, len(language)]) + language)
    body = bytes([0, 1, 0xC1, 0, 0, 0xE0 | PRIVATE_PID >> 8, PRIVATE_PID & 0xFF, 0xF0, 0]) + streams
    section = bytes([0x02, 0xB0 | (len(body) + 4) >> 8, (len(body) + 4) & 0xFF]) + body
    return section + crc32_mpeg(section).to_bytes(4, 'big')


def color(y, cr, cb, opaque):
    """A 16-bit color of table 5.6."""
    return y << 11 | (1 if opaque else 0) << 10 | cr << 5 | cb


def encode_bitmap(lines, width):
    """Codes the set pixels of each line with the tokens of table 5.8, each line ending with an end of line token."""
    bits = []

    def put(value, count):
        for index in range(count - 1, -1, -1):
            bits.append(value >> index & 1)

    for line in lines:
        x = 0
        runs = []
        while x < width:
            value = line[x]
            end = x
            while end < width and line[end] == value:
                end += 1
            runs.append((value, end - x))
            x = end
        index = 0
        while index < len(runs):
            value, length = runs[index]
            if value == 1:
                if length <= 8 and index + 1 < len(runs) and runs[index + 1][1] <= 32:
                    put(1, 1)
                    put(length & 7, 3)
                    put(runs[index + 1][1] & 31, 5)
                    index += 2
                    continue
                while length > 0:
                    take = min(16, length)
                    put(0b001, 3)
                    put(take & 15, 4)
                    length -= take
            else:
                if index == len(runs) - 1:
                    index += 1
                    continue  # undefined pixels on the right are zeros
                while length > 0:
                    take = min(64, length)
                    put(0b01, 2)
                    put(take & 63, 6)
                    length -= take
            index += 1
        put(0b00001, 5)
    while len(bits) % 8:
        bits.append(0)
    return bytes(sum(bit << (7 - index) for index, bit in enumerate(bits[at:at + 8])) for at in range(0, len(bits), 8))


def simple_bitmap(left, top, lines, character, frame=None, outline=None, shadow=None):
    width = len(lines[0])
    height = len(lines)
    right = left + width - 1
    bottom = top + height - 1
    style = (4 if frame else 0) | (1 if outline else 2 if shadow else 0)
    out = bytearray([style])
    out += character.to_bytes(2, 'big')
    out += coordinates(left, top) + coordinates(right, bottom)
    if frame:
        (frame_left, frame_top, frame_right, frame_bottom), frame_color = frame
        out += coordinates(frame_left, frame_top) + coordinates(frame_right, frame_bottom)
        out += frame_color.to_bytes(2, 'big')
    if outline:
        thickness, outline_color = outline
        out += bytes([thickness]) + outline_color.to_bytes(2, 'big')
    elif shadow:
        right_offset, bottom_offset, shadow_color = shadow
        out += bytes([right_offset << 4 | bottom_offset]) + shadow_color.to_bytes(2, 'big')
    coded = encode_bitmap(lines, width)
    out += len(coded).to_bytes(2, 'big') + coded
    return bytes(out)


def coordinates(horizontal, vertical):
    return bytes([horizontal >> 4, (horizontal & 15) << 4 | vertical >> 8, vertical & 0xFF])


def message_body(standard, in_cue, frames, bitmap, pre_clear=False, immediate=False):
    body = bytearray(b'eng')
    body.append((0x80 if pre_clear else 0) | (0x40 if immediate else 0) | standard)
    body += (in_cue & 0xFFFFFFFF).to_bytes(4, 'big')
    body += bytes([0x10 | frames >> 8, frames & 0xFF])
    body += len(bitmap).to_bytes(2, 'big') + bitmap
    return bytes(body)


def messages(body, segmented=False, table_extension=0):
    """The subtitle_message()s carrying a message body, segmented in equal parts (stuffed) when asked, in as few
    segments as keep each message within 1024 bytes."""
    segments = 1
    if segmented:
        segments = 2
        while 9 + -(-len(body) // segments) + 4 > 1024:
            segments += 1
    if segments == 1:
        section_length = 1 + len(body) + 4
        head = bytes([0xC6, 0x30 | section_length >> 8, section_length & 0xFF, 0x00])
        section = head + body
        return [section + crc32_mpeg(section).to_bytes(4, 'big')]
    size = -(-len(body) // segments)
    pad = size * segments - len(body)
    if pad == 0:
        padded = body
    elif pad == 1:
        padded = body + b'\x80'
    else:
        padded = body + bytes([0x80, pad - 2]) + b'\x00' * (pad - 2)
    result = []
    for number in range(segments):
        part = padded[number * size:(number + 1) * size]
        section_length = 1 + 5 + len(part) + 4
        head = bytes([0xC6, 0x30 | section_length >> 8, section_length & 0xFF, 0x40,
                      table_extension >> 8, table_extension & 0xFF,
                      (segments - 1) >> 4, ((segments - 1) & 15) << 4 | number >> 8, number & 0xFF])
        section = head + part
        result.append(section + crc32_mpeg(section).to_bytes(4, 'big'))
    return result


# ---------------------------------------------------------------- the reference decoder (from the specification)

def ycbcr_to_rgb(y, cb, cr, high_definition):
    kr, kb = (0.2126, 0.0722) if high_definition else (0.299, 0.114)
    luma = (y - 16) / 219
    u = (cb - 128) / 224
    v = (cr - 128) / 224
    r = luma + 2 * (1 - kr) * v
    b = luma + 2 * (1 - kb) * u
    g = (luma - kr * r - kb * b) / (1 - kr - kb)
    return tuple(int(math.floor(min(1.0, max(0.0, c)) * 255 + 0.5)) for c in (r, g, b))


def rgba(value, high_definition):
    if value == 0:
        return (0, 0, 0, 0)
    y = value >> 11 & 31
    opaque = value >> 10 & 1
    cr = value >> 5 & 31
    cb = value & 31
    return ycbcr_to_rgb(y << 3, cb << 3, cr << 3, high_definition) + (255 if opaque else 128,)


class Picture:
    def __init__(self, x, y, width, height, pixels, top, bottom, out):
        self.x, self.y, self.width, self.height, self.pixels = x, y, width, height, pixels
        self.top, self.bottom, self.out = top, bottom, out


def draw(spec, canvas, high_definition, out):
    left, top, lines, character, frame, outline, shadow = spec
    width, height = len(lines[0]), len(lines)
    right, bottom = left + width - 1, top + height - 1
    thickness = outline[0] if outline else 0
    shadow_right, shadow_bottom = (shadow[0], shadow[1]) if shadow else (0, 0)
    box = [left - thickness, top - thickness, right + max(thickness, shadow_right), bottom + max(thickness,
                                                                                               shadow_bottom)]
    if frame:
        f = frame[0]
        box = [min(box[0], f[0]), min(box[1], f[1]), max(box[2], f[2]), max(box[3], f[3])]
    box = [max(box[0], 0), max(box[1], 0), min(box[2], canvas[0] - 1), min(box[3], canvas[1] - 1)]
    box_width, box_height = box[2] - box[0] + 1, box[3] - box[1] + 1
    layer = [[0] * box_width for _ in range(box_height)]

    def put(x, y, value):
        if box[0] <= x <= box[2] and box[1] <= y <= box[3]:
            layer[y - box[1]][x - box[0]] = value

    if frame and frame[1] != 0:
        for y in range(frame[0][1], frame[0][3] + 1):
            for x in range(frame[0][0], frame[0][2] + 1):
                put(x, y, 1)
    edge = outline[1] if outline else shadow[2] if shadow else 0
    if edge != 0:
        for row in range(height):
            for column in range(width):
                if not lines[row][column]:
                    continue
                if thickness > 0:
                    for dy in range(-thickness, thickness + 1):
                        for dx in range(-thickness, thickness + 1):
                            if dx * dx + dy * dy <= thickness * thickness:
                                put(left + column + dx, top + row + dy, 2)
                elif shadow:
                    put(left + column + shadow_right, top + row + shadow_bottom, 2)
    if character != 0:
        for row in range(height):
            for column in range(width):
                if lines[row][column]:
                    put(left + column, top + row, 3)
    palette = [(0, 0, 0, 0), rgba(frame[1] if frame else 0, high_definition), rgba(edge, high_definition),
               rgba(character, high_definition)]
    pixels = bytearray()
    for row in layer:
        for value in row:
            pixels += bytes(palette[value])
    return Picture(box[0], box[1], box_width, box_height, bytes(pixels), box[1], box[3], out)


def text_lines(width, height, seed, density):
    generator = random.Random(seed)
    lines = []
    for row in range(height):
        line = []
        while len(line) < width:
            on = generator.random() < density
            length = generator.randint(1, 12 if on else 20)
            line += [1 if on else 0] * length
        lines.append(line[:width])
    return lines


def main():
    ts_path, tsv_path = sys.argv[1], sys.argv[2]
    writer = Writer()
    # (time in ticks from START, standard, frames, bitmap spec, flags)
    plain = (100, 380, text_lines(200, 24, 1, 0.4), color(28, 16, 16, True), None, None, None)
    framed = (120, 420, text_lines(160, 20, 2, 0.35), color(24, 24, 10, True),
              ((110, 410, 300, 445), color(4, 16, 16, False)), (2, color(2, 16, 16, True)), None)
    big = (40, 200, text_lines(640, 80, 3, 0.5), color(31, 16, 16, True), None, None, (3, 2, color(3, 16, 16, True)))
    immediate = (60, 500, text_lines(120, 16, 4, 0.45), color(20, 8, 26, True), None, None, None)
    full_hd = (700, 980, text_lines(300, 30, 5, 0.4), color(26, 20, 12, False), None, (1, color(6, 16, 16, True)),
               None)
    events = [
        (1 * SECOND, 'message', dict(standard=0, frames=60, spec=plain)),
        (2 * SECOND, 'message', dict(standard=0, frames=90, spec=framed)),
        (int(3.5 * SECOND), 'message', dict(standard=0, frames=48, spec=big, pre_clear=True, segmented=True)),
        (int(4.5 * SECOND), 'reserved', None),
        (6 * SECOND, 'immediate', dict(standard=1, frames=50, spec=immediate, immediate=True)),
        (int(8.5 * SECOND), 'badcrc', None),
        (9 * SECOND, 'message', dict(standard=3, frames=120, spec=full_hd, pre_clear=True)),
    ]
    writer.sections(0, pat())
    writer.sections(PMT_PID, pmt())
    reference = []
    sent = {}
    for half in range(0, 25):
        time = half * SECOND // 2
        if half % 4 == 0:
            writer.sections(0, pat())
            writer.sections(PMT_PID, pmt())
        writer.pes(PRIVATE_PID, START + time, b'smalt', START + time - 9000)
        for at, kind, args in events:
            if id(args) in sent or kind in sent:
                continue
            send_at = at - SECOND // 2 if kind != 'immediate' else at
            if not (time >= send_at and time - send_at < SECOND // 2):
                continue
            sent[kind if args is None else id(args)] = True
            if kind == 'reserved':
                body = message_body(7, START + at, 30, simple_bitmap(*plain[:4]))
                for section in messages(body):
                    writer.sections(SUBTITLE_PID, section)
                continue
            if kind == 'badcrc':
                body = message_body(0, START + at, 30, simple_bitmap(*plain[:4]))
                section = bytearray(messages(body)[0])
                section[-1] ^= 0x5A
                writer.sections(SUBTITLE_PID, bytes(section))
                continue
            spec = args['spec']
            bitmap = simple_bitmap(spec[0], spec[1], spec[2], spec[3], frame=spec[4], outline=spec[5],
                                   shadow=spec[6])
            body = message_body(args['standard'], START + at, args['frames'], bitmap,
                                pre_clear=args.get('pre_clear', False), immediate=args.get('immediate', False))
            sections = messages(body, args.get('segmented', False), table_extension=7)
            if args.get('segmented', False):
                assert len(messages(body)[0]) > 1024 and len(sections) > 2, 'the message must need three segments'
            for section in sections:
                writer.sections(SUBTITLE_PID, section)
            reference.append((at, args))
    with open(ts_path, 'wb') as file:
        file.write(writer.out)
    write_reference(reference, tsv_path)


def write_reference(messages_sent, path):
    """Plays the messages as a decoder shows them and writes the cues."""
    canvases = {0: (720, 480), 1: (720, 576), 2: (1280, 720), 3: (1920, 1080)}
    states = []  # (time in microseconds, canvas, pictures)
    shown = []
    canvas = (720, 480)

    def publish(time):
        states.append((time, canvas, list(shown)))

    def expire(limit):
        while shown:
            first = min(picture.out for picture in shown)
            if first > limit:
                return
            shown[:] = [picture for picture in shown if picture.out > first]
            publish(first)

    for at, args in messages_sent:
        micros = at * 100 // 9
        expire(micros)
        standard = args['standard']
        canvas = canvases[standard]
        frames = args['frames']
        duration = frames * 1001000000 // 30000 if standard == 0 else frames * 40000 if standard == 1 \
            else frames * 1001000000 // 60000
        picture = draw(args['spec'], canvas, standard >= 2, micros + duration)
        if args.get('pre_clear'):
            shown.clear()
        shown[:] = [other for other in shown if not (other.top <= picture.bottom and picture.top <= other.bottom)]
        shown.append(picture)
        publish(micros)
    expire(1 << 62)
    cues = []
    for index, (time, screen_canvas, pictures) in enumerate(states):
        if not pictures:
            continue
        end = states[index + 1][0] if index + 1 < len(states) else None
        assert end is not None and end > time
        cues.append((time, end, screen_canvas, pictures))
    with open(path, 'w', newline='\n') as file:
        file.write('# cue\tstart\tend\tcanvas_width\tcanvas_height\tx\ty\twidth\theight\trgba_zlib_base64\n')
        for number, (start, end, screen_canvas, pictures) in enumerate(cues):
            for picture in pictures:
                data = base64.b64encode(zlib.compress(picture.pixels, 9)).decode('ascii')
                file.write(f'{number}\t{start}\t{end}\t{screen_canvas[0]}\t{screen_canvas[1]}\t{picture.x}\t'
                           f'{picture.y}\t{picture.width}\t{picture.height}\t{data}\n')


if __name__ == '__main__':
    main()
