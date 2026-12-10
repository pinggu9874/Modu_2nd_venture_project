"""SSV1: big endian, UUID16, sequence uint64, terminal byte, count uint16.
Each frame: PTS uint64, width/height uint16, config byte, length uint32, HEVC bytes.
No transcoding, JPEG substitution, timestamps inferred from packet order, or AI.
"""
import struct
import uuid

MAX_PACKET = 524288

def parse_packet(raw):
    if not isinstance(raw, bytes) or not 31 <= len(raw) <= MAX_PACKET:
        raise ValueError('packet_size')
    magic, stream, sequence, terminal, count = struct.unpack_from('>4s16sQBH', raw)
    if magic != b'SSV1' or sequence > 1000000 or terminal not in (0, 1) or not 0 <= count <= 32:
        raise ValueError('packet_header')
    if (terminal == 1) != (count == 0): raise ValueError('packet_terminal')
    offset = 31; frames = []
    for _ in range(count):
        if offset + 17 > len(raw): raise ValueError('frame_header')
        pts, width, height, config, size = struct.unpack_from('>QHHBI', raw, offset)
        offset += 17
        if pts > 2**63-1 or (width, height) not in ((720,1280),(1280,720),(504,896),(896,504),(360,640),(640,360)) or config not in (0,1) or not 1 <= size <= MAX_PACKET-48 or offset+size > len(raw):
            raise ValueError('frame_bounds')
        frames.append((pts,width,height,bool(config),raw[offset:offset+size]));offset += size
    if offset != len(raw): raise ValueError('packet_trailing_bytes')
    return uuid.UUID(bytes=stream), sequence, bool(terminal), frames

def make_packet(stream, sequence, frames=(), terminal=False):
    raw=struct.pack('>4s16sQBH',b'SSV1',stream.bytes,sequence,int(terminal),len(frames))
    for pts,w,h,config,data in frames: raw += struct.pack('>QHHBI',pts,w,h,int(config),len(data))+data
    parse_packet(raw)
    return raw
