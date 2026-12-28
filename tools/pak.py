import struct, sys, zlib

KEY = bytes([0x5A, 0xA7, 0x3C, 0x91, 0xE4, 0x28, 0x6F, 0xD3, 0x19, 0x8B, 0x4E, 0xC2, 0x77, 0xF5, 0x0D, 0xB6])


def xor(data):
    key = (KEY * (len(data) // len(KEY) + 1))[:len(data)]
    return bytes(a ^ b for a, b in zip(data, key)) if len(data) < 1 << 20 else _xor_np(data)


def _xor_np(data):
    import numpy as np
    a = np.frombuffer(data, np.uint8)
    return (a ^ np.resize(np.frombuffer(KEY, np.uint8), a.size)).tobytes()


def read(path):
    b = open(path, 'rb').read()
    assert b[:4] == b'PDVK'
    head4 = b[4:8]
    n = struct.unpack_from('<I', b, 8)[0]
    o, entries = 12, []
    for _ in range(n):
        l = struct.unpack_from('<H', b, o)[0]; o += 2; eid = b[o:o + l].decode(); o += l
        l = struct.unpack_from('<H', b, o)[0]; o += 2; mime = b[o:o + l].decode(); o += l
        flags = b[o]; off, stored, orig = struct.unpack_from('<QQQ', b, o + 1); o += 25
        entries.append([eid, mime, flags, b[off:off + stored], orig])
    return head4, entries


def write(path, head4, entries):
    index = b''.join(struct.pack('<H', len(e[0].encode())) + e[0].encode() +
                     struct.pack('<H', len(e[1].encode())) + e[1].encode() + b'\0' * 25 for e in entries)
    off = 12 + len(index)
    out_index = b''
    for eid, mime, flags, blob, orig in entries:
        out_index += struct.pack('<H', len(eid.encode())) + eid.encode() + struct.pack('<H', len(mime.encode())) + mime.encode()
        out_index += bytes([flags]) + struct.pack('<QQQ', off, len(blob), orig)
        off += len(blob)
    with open(path, 'wb') as f:
        f.write(b'PDVK' + head4 + struct.pack('<I', len(entries)) + out_index)
        for e in entries:
            f.write(e[3])


def pack(data, flags):
    return xor(zlib.compress(data, 9) if flags & 1 else data)


if __name__ == '__main__':
    src, eid, newfile, dst = sys.argv[1:5]
    add_mime = sys.argv[6] if len(sys.argv) > 6 and sys.argv[5] == '--add' else None
    head4, entries = read(src)
    data = open(newfile, 'rb').read()
    if add_mime and not any(e[0] == eid for e in entries):
        flags = 0 if add_mime.startswith(('image/', 'audio/', 'video/')) else 1
        entries.append([eid, add_mime, flags, pack(data, flags), len(data)])
    for e in entries:
        if e[0] == eid:
            e[3] = pack(data, e[2])
            e[4] = len(data)
            break
    else:
        sys.exit('no entry ' + eid)
    write(dst, head4, entries)
    _, check = read(dst)
    got = [c for c in check if c[0] == eid][0]
    back = zlib.decompress(xor(got[3])) if got[2] & 1 else xor(got[3])
    assert back == data
    print('ok', len(entries), 'entries')
