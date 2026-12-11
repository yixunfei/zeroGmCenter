// COUNT/SUM(CRC32) never travel through Number; compare canonical integer strings.
export function parseSnapshot(rows, failure) {
  if (
    !Array.isArray(rows) ||
    rows.length !== 1 ||
    rows[0] === null ||
    typeof rows[0] !== 'object' ||
    Array.isArray(rows[0]) ||
    Object.keys(rows[0]).sort().join(',') !== 'digest,n'
  )
    throw failure('expected one snapshot row with n and digest');
  const { n, digest } = rows[0];
  for (const [key, value] of Object.entries({ n, digest }))
    if (typeof value !== 'string' || !/^[0-9]+$/.test(value)) throw failure(`unparsable snapshot ${key}`);
  return { n: BigInt(n), digest: BigInt(digest).toString() };
}
