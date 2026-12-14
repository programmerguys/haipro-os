// SPDX-License-Identifier: Apache-2.0
/** Keep only the order of surviving identities. Never retain a removed item or its old payload. */
export function holdVisibleOrder<T extends {id: string}>(rows: T[], held: readonly string[] | null): T[] {
  if (!held?.length || rows.length < 2) return rows;
  const current = new Map(rows.map(row => [row.id, row]));
  const keep = new Set(held);
  if (current.size !== rows.length || keep.size !== held.length) return rows;
  const ordered = held.filter(id => current.has(id));
  let next = 0;
  const projected = rows.map(row => keep.has(row.id) ? current.get(ordered[next++])! : row);
  return projected.every((row, i) => row === rows[i]) ? rows : projected;
}
