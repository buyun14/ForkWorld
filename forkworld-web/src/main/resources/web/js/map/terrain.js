// A is the comparison baseline. Added chunks exist only on B, deleted ones only on A.
export function tileIndex(chunks) {
  const index = new Map();
  for (const [x, z, , , status] of chunks) {
    const key = Math.floor(x / 16) + ',' + Math.floor(z / 16);
    const mask = status === 1 ? 2 : status === 3 ? 1 : 3;
    index.set(key, (index.get(key) || 0) | mask);
  }
  return index;
}

export function parentIndex(children) {
  const result = new Map();
  for (const [key, mask] of children) {
    const [x, z] = key.split(',').map(Number);
    const parent = Math.floor(x / 2) + ',' + Math.floor(z / 2);
    result.set(parent, (result.get(parent) || 0) | mask);
  }
  return result;
}

export function tileKey(ref, dim, tx, tz, lod = 0, ceiling = null) {
  const base = [ref, dim, tx, tz].join('|');
  return lod || ceiling !== null ? base + '|' + lod + '|' + ceiling : base;
}

// Each side has its own camera-relative clip. In swipe mode the hidden half costs no requests.
export function visibleTiles(index, refs, dim, w, h, camX, camZ, ppc, cut, swipe, lod = 0, ceiling = null) {
  const tiles = [];
  const size = ppc * (16 << lod);
  const ox = w / 2 - camX * ppc;
  const oz = h / 2 - camZ * ppc;
  const top = Math.floor(-oz / size);
  const bottom = Math.ceil((h - oz) / size);
  for (const [side, ref] of refs.entries()) {
    const start = swipe && side ? cut : 0;
    const end = swipe && !side ? cut : w;
    if (start >= end) continue;
    const left = Math.floor((start - ox) / size);
    const right = Math.ceil((end - ox) / size);
    function add(tx, tz, mask) {
      if (!(mask & (1 << side))) return;
      const x = ox + tx * size;
      const z = oz + tz * size;
      const distance = (x + size / 2 - (start + end) / 2) ** 2 + (z + size / 2 - h / 2) ** 2;
      tiles.push({ key: tileKey(ref, dim, tx, tz, lod, ceiling), ref, dim, tx, tz, lod, ceiling, side, x, z, size, distance });
    }
    if ((right - left) * (bottom - top) > index.size) {
      for (const [key, mask] of index) {
        const [tx, tz] = key.split(',').map(Number);
        if (tx >= left && tx < right && tz >= top && tz < bottom) add(tx, tz, mask);
      }
    } else {
      for (let tz = top; tz < bottom; tz++)
        for (let tx = left; tx < right; tx++) add(tx, tz, index.get(tx + ',' + tz));
    }
  }
  return tiles.sort((a, b) => a.distance - b.distance);
}

export async function decodeTile(blob) {
  if (typeof createImageBitmap === 'function') return createImageBitmap(blob);
  const image = new Image();
  image.src = URL.createObjectURL(blob);
  try {
    await image.decode();
    return image;
  } finally {
    URL.revokeObjectURL(image.src);
  }
}
