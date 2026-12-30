// A lab export is evidence from another world. It never becomes a local index entry.
export function labRecords(data, dimension) {
  if (data?.format !== 'forkworld-structures-1' || data.dimension !== dimension)
    throw Error('请使用相同维度的 ForkWorld 结构导出文件');
  if (!Array.isArray(data.starts) || !data.starts.length || data.starts.length > 512)
    throw Error('每次对照需要 1–512 条记录');
  return data.starts.map(({ id, x1, y1, z1, x2, y2, z2 }) => {
    if (typeof id !== 'string' || !/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(id) || id.length > 256 ||
        ![x1,y1,z1,x2,y2,z2].every(v => Number.isInteger(v) && Math.abs(v) <= 30000000) ||
        x1 > x2 || y1 > y2 || z1 > z2) throw Error('结构记录无效');
    return { id,x1,y1,z1,x2,y2,z2, x:Math.floor((x1+x2)/2),z:Math.floor((z1+z2)/2),kind:'隔离服记录',lab:true };
  });
}

export function exportRecords(starts, dimension, ref) {
  return {format:'forkworld-structures-1',dimension,ref,
    starts:starts.map(({id,x1,y1,z1,x2,y2,z2}) => ({id,x1,y1,z1,x2,y2,z2}))};
}
