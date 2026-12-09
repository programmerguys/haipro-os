// SPDX-License-Identifier: Apache-2.0
/**
 * StateCells from JS (spec §3.2–§3.4): small named cells in TakuAgent's `live_state/agent.kv`, read back exactly as
 * the previous generation of this app's code left them — across a hot cut, a rollback, an APK swap or a
 * `kill -9`. The store itself is native (live kernel `com.haipro.live.state`, reached through the Live-OS seam
 * `liveOsCall('state.*')`); the codecs, migrations and lifetimes live here, so a hot JS update can evolve them.
 *
 * Rules (spec §3.3), applied by this client together with the native store:
 * 1. Readers ignore fields they do not know; a major version changes only for a breaking change.
 * 2. A cell at version N ≥ 2 has a downgrade to N-1. Every write sends both encodings; native writes the older
 *    one while this generation is still in its trial, so input typed in those seconds survives a rollback.
 * 3. A value above the reader's version is parked by native (`quarantine/<key>@<v>`), never deleted.
 * 4. Migrations `vN → vN+1` are pure functions on the decoded JSON, run lazily on read, never written back.
 * 5. Lifetimes use the wall clock defensively: past its TTL, or more than a TTL in the future (the clock went
 *    back), a value reads as expired.
 *
 * Pure logic, no React or Expo import; liveOsInstall.ts provides the bound handle. Every call is synchronous
 * (the native side stays in memory) except `dump`, and none throws: a failure reads as an outcome.
 */
import type {LiveOs, LiveOsAnswer} from './liveOs';

export type CellSpec<T> = {
  /** Dotted type name, as in spec/live-state/cells.json. */
  type: string;
  /** The major version this code writes. */
  version: number;
  /** The oldest major version this code still reads. */
  minRead: number;
  /** Bound on the UTF-8 JSON payload. */
  maxBytes: number;
  /** 0 = never expires. */
  ttlMs: number;
  /** Latest-version JSON value → value, or null to refuse it. */
  decode: (payload: unknown) => T | null;
  /** Value → latest-version JSON value. */
  encode: (value: T) => unknown;
  /** `migrate[n]`: version n → n+1. */
  migrate?: Record<number, (payload: unknown) => unknown>;
  /** `downgrade[n]`: version n → n-1, for trial-time writes. Required from version 2 on. */
  downgrade?: Record<number, (payload: unknown) => unknown>;
};

/** How a read went; only `restored` carries a value. */
export type ReadOutcome = 'restored' | 'absent' | 'expired' | 'unknown-version' | 'too-old' | 'corrupt' | 'torn' | 'unavailable' | 'failed';

export type CellRead<T> = {outcome: ReadOutcome; value: T | null; version?: number; writtenAt?: number};

export type StateCellsOptions = {now?: () => number};

const READ_REASONS: Record<string, ReadOutcome> = {ABSENT: 'absent', UNKNOWN_VERSION: 'unknown-version', TORN: 'torn'};

export function utf8Length(text: string): number {
  let bytes = 0;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code < 0x80) bytes += 1;
    else if (code < 0x800) bytes += 2;
    else if (code >= 0xd800 && code < 0xdc00 && i + 1 < text.length) { bytes += 4; i += 1; } else bytes += 3;
  }
  return bytes;
}

/** Checks the evolution rules a spec must satisfy (rule 2 and 4); returns the problems, empty when sound. */
export function specProblems(spec: CellSpec<unknown>): string[] {
  const problems: string[] = [];
  if (!Number.isInteger(spec.version) || spec.version < 0 || !Number.isInteger(spec.minRead) || spec.minRead < 0 || spec.minRead > spec.version) {
    problems.push(`${spec.type}: version ${spec.version} minRead ${spec.minRead}`);
  }
  for (let v = spec.minRead; v < spec.version; v += 1) if (typeof spec.migrate?.[v] !== 'function') problems.push(`${spec.type}: no migration v${v}->v${v + 1}`);
  if (spec.version >= 2 && typeof spec.downgrade?.[spec.version] !== 'function') problems.push(`${spec.type}: v${spec.version} needs a downgrade`);
  if (!(spec.maxBytes > 0 && spec.maxBytes <= 16384 - 13)) problems.push(`${spec.type}: maxBytes ${spec.maxBytes}`);
  return problems;
}

/** Runs the migrations from `from` up to the spec's version. Throws when a step is missing or fails. */
export function upgrade(spec: CellSpec<unknown>, payload: unknown, from: number): unknown {
  let current = payload;
  for (let v = from; v < spec.version; v += 1) {
    const step = spec.migrate?.[v];
    if (typeof step !== 'function') throw new Error(`no migration v${v}`);
    current = step(current);
  }
  return current;
}

/** True when `writtenAt` is more than `ttlMs` away from `now`, in either direction. */
export function expired(writtenAt: number, ttlMs: number, now: number): boolean {
  if (!(ttlMs > 0)) return false;
  const age = now - writtenAt;
  return age > ttlMs || -age > ttlMs;
}

export function createStateCells(liveOs: Pick<LiveOs, 'available' | 'call' | 'callAsync'> | null | undefined, options: StateCellsOptions = {}) {
  const now = options.now ?? (() => Date.now());
  const call = (name: string, args: unknown): LiveOsAnswer => {
    if (!liveOs) return {ok: false, code: 'LIVEOS_UNAVAILABLE'};
    try { return liveOs.call(name, args); } catch { return {ok: false, code: 'LIVEOS_CALL_FAILED'}; }
  };
  const available = () => { try { return !!liveOs?.available(); } catch { return false; } };

  return {
    available,
    /** Reads, migrates and decodes `key`; never throws. */
    read<T>(key: string, spec: CellSpec<T>): CellRead<T> {
      const answer = call('state.get', {key, maxVersion: spec.version});
      if (!answer.ok) return {outcome: answer.code === 'LIVEOS_UNAVAILABLE' || answer.code === 'LIVEOS_UNKNOWN_CALL' ? 'unavailable' : 'failed', value: null};
      if (answer.found !== true) return {outcome: READ_REASONS[String(answer.reason)] ?? 'absent', value: null};
      const version = Number(answer.version), writtenAt = Number(answer.writtenAt);
      if (!Number.isInteger(version) || version < spec.minRead) return {outcome: 'too-old', value: null, version};
      if (expired(writtenAt, spec.ttlMs, now())) return {outcome: 'expired', value: null, version, writtenAt};
      try {
        const value = spec.decode(upgrade(spec as CellSpec<unknown>, JSON.parse(String(answer.json)), version));
        return value === null || value === undefined ? {outcome: 'corrupt', value: null, version, writtenAt} : {outcome: 'restored', value, version, writtenAt};
      } catch {
        return {outcome: 'corrupt', value: null, version, writtenAt};
      }
    },
    /** Encodes and writes `value` (with its previous-version encoding when the spec has one). */
    write<T>(key: string, spec: CellSpec<T>, value: T): boolean {
      let json: string, prev: {version: number; json: string} | undefined;
      try {
        const encoded = spec.encode(value);
        json = JSON.stringify(encoded);
        const down = spec.downgrade?.[spec.version];
        if (typeof down === 'function') prev = {version: spec.version - 1, json: JSON.stringify(down(encoded))};
      } catch {
        return false;
      }
      if (typeof json !== 'string' || utf8Length(json) > spec.maxBytes || (prev && utf8Length(prev.json) > spec.maxBytes)) return false;
      const answer = call('state.put', prev ? {key, version: spec.version, json, prev} : {key, version: spec.version, json});
      return answer.ok;
    },
    /** Clears `key` (a newer-version value is parked by native instead). */
    clear(key: string, spec: Pick<CellSpec<unknown>, 'version'>): boolean {
      return call('state.remove', {key, maxVersion: spec.version}).ok;
    },
    keys(prefix: string): string[] {
      const answer = call('state.keys', {prefix});
      return answer.ok && Array.isArray(answer.keys) ? answer.keys.filter((k): k is string => typeof k === 'string') : [];
    },
    /** Everything stored (parked values included), off the JS thread. */
    async dump(): Promise<LiveOsAnswer> {
      if (!liveOs) return {ok: false, code: 'LIVEOS_UNAVAILABLE'};
      try { return await liveOs.callAsync('state.dump', {}); } catch { return {ok: false, code: 'LIVEOS_CALL_FAILED'}; }
    },
  };
}

export type StateCells = ReturnType<typeof createStateCells>;
