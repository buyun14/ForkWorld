"""Read trusted, small lab MCA files only. Never use this script as a deletion classifier."""
from pathlib import Path
import collections, struct, sys, zlib, io, hashlib, json

def nbt(raw):
    f = io.BytesIO(raw)

    def num(fmt):
        return struct.unpack(fmt, f.read(struct.calcsize(fmt)))[0]

    def name():
        return f.read(num('>H')).decode('utf8', 'replace')

    def tag(t):
        if t == 8:
            return name()
        if t == 9:
            kind = num('B')
            return [tag(kind) for _ in range(num('>i'))]
        if t == 10:
            d = {}
            while (kind := num('B')):
                n = name()
                d[n] = tag(kind)
            return d
        if t in (7, 11, 12):
            return f.read(num('>i') * {7: 1, 11: 4, 12: 8}[t])
        return num(['', 'b', '>h', '>i', '>q', '>f', '>d'][t])
    if num('B') != 10:
        raise ValueError('Expected compound')
    name()
    return tag(10)

def inspect(path):
    hashes = {}
    phases = collections.Counter()
    count = 0
    total = 0
    disk = 0
    for fn in sorted(Path(path).glob('r.*.mca')):
        disk += getattr(fn.stat(), 'st_blocks', 0) * 512
        with fn.open('rb') as f:
            h = f.read(4096)
            for i in range(0, 4096, 4):
                if not h[i + 3]:
                    continue
                f.seek(int.from_bytes(h[i:i + 3], 'big') * 4096)
                n = int.from_bytes(f.read(4), 'big')
                if f.read(1) != b'\x02':
                    raise ValueError('Expected zlib')
                c = nbt(zlib.decompress(f.read(n - 1)))
                total += 1
                cells = []
                for sec in c['sections']:
                    state = sec.get('block_states')
                    if not state:
                        continue
                    palette = state['palette']
                    if palette == ['minecraft:air']:
                        continue
                    bits = max(4, (len(palette) - 1).bit_length())
                    per = 64 // bits
                    words = [w[0] for w in struct.iter_unpack('>Q', state.get('data', b''))]
                    for j in range(4096):
                        value = palette[0 if len(palette) == 1 else words[j // per] >> j % per * bits & (1 << bits) - 1]
                        if value != 'minecraft:air':
                            cells.append((sec['Y'], j, value))
                if cells:
                    hashes[str((c['xPos'], c['zPos']))] = hashlib.sha256(json.dumps(sorted(cells), sort_keys=True).encode()).hexdigest()
                    count += len(cells)
                else:
                    assert not c['block_entities']
                    phases[c['Status']] += 1
    return dict(allocatedBytes=disk or None, slots=total, nonAirChunks=len(hashes), nonAirBlocks=count, emptyByStatus=phases, blockDigest=hashlib.sha256(json.dumps(hashes, sort_keys=True).encode()).hexdigest())

if __name__ == "__main__":
    root = Path(sys.argv[1])
    results = {k: inspect(root / k / "round1") for k in "ABCD"}
    print(json.dumps(results, indent=2))
    if any(not r["nonAirBlocks"] for r in results.values()):
        sys.exit("Missing test terrain")
    if len({r["blockDigest"] for r in results.values()}) != 1:
        sys.exit("Non-air blocks differ")
    if not results["A"]["slots"] == results["D"]["slots"] < results["B"]["slots"] == results["C"]["slots"]:
        sys.exit("Expected save-path difference not reproduced")
