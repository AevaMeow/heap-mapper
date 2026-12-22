"""Upstream KTest v3 container (network byte order); object payload ABI is separate."""
from struct import unpack
from domain import Refusal, project


def decode(data, c):
    pos = 0

    def take(n):
        nonlocal pos
        if n > len(data) - pos:
            raise Refusal('NOT_EVALUATED', 'truncated KTest record')
        pos += n
        return data[pos-n:pos]

    def u32(): return unpack('>I', take(4))[0]
    def blob(): return take(u32())

    if take(5) != b'KTEST' or u32() != 3:
        raise Refusal('UNSUPPORTED', 'expected upstream KTest v3')
    for _ in range(u32()):
        blob()  # argv is provenance, never a command
    u32(); u32()  # symbolic argv count and size
    if u32() != 2:
        raise Refusal('UNSUPPORTED', 'expected exactly values and indices')
    objects = {}
    for _ in range(2):
        name, payload = blob(), blob()
        objects[name] = payload
    if pos != len(data) or set(objects) != {b'values', b'indices'}:
        raise Refusal('NOT_EVALUATED', 'ambiguous object names or trailing data')
    idx = objects[b'indices']
    width = len(c.links)
    if len(objects[b'values']) != 8 or len(idx) != 2*width + 1:
        raise Refusal('NOT_EVALUATED', 'payload length differs from driver ABI')
    if any(n > 2 for n in idx):
        raise Refusal('INVALID', 'index outside the driver pool (klee_assume violated)')

    def ref(i): return f'slot{i}' if i else None
    storage = {ref(i+1): (value, {k: ref(idx[i*width+j]) for j, k in enumerate(c.links)})
               for i, value in enumerate(unpack('<ii', objects[b'values']))}
    return project(c, ref(idx[-1]), storage)
