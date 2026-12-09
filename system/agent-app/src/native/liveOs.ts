/**
 * The Live-OS seam on the JS side (docs/live-os/README.md): every Live-OS call the app makes (StateCells
 * `state.*`, policy-table diagnostics, …) goes through one native function, `liveOsCall(name, argsJson)`
 * (modules/taku-agent liveos/LiveOsHost.kt). Pure logic, no React or Expo import, so node tests can drive it;
 * liveOsInstall.ts binds it to the TakuAgent module.
 *
 * `call` is synchronous on the JS thread: use it only for in-memory native handlers. `callAsync` runs the
 * handler on a native background thread. Neither throws: a missing module (web, gallery, an APK older than
 * PR A0), a native exception or a malformed answer all come back as `{ok: false, code}`.
 */
export type LiveOsNative = {
  liveOsCall?: (name: string, argsJson: string) => string;
  liveOsCallAsync?: (name: string, argsJson: string) => Promise<string>;
};

export type LiveOsFailure = {ok: false; code: string};
export type LiveOsSuccess = {ok: true} & Record<string, unknown>;
export type LiveOsAnswer = LiveOsSuccess | LiveOsFailure;

/** No native module (web, gallery, an older APK). */
export const LIVEOS_UNAVAILABLE = 'LIVEOS_UNAVAILABLE';
/** The arguments could not be serialized (a cycle, a BigInt). */
export const LIVEOS_BAD_ARGS = 'LIVEOS_BAD_ARGS';
/** Native threw instead of answering, or answered something that is not a JSON object. */
export const LIVEOS_CALL_FAILED = 'LIVEOS_CALL_FAILED';
export const LIVEOS_BAD_ANSWER = 'LIVEOS_BAD_ANSWER';

const failure = (code: string): LiveOsFailure => ({ok: false, code});

function encode(args: unknown): string | null {
  try {
    const json = JSON.stringify(args ?? {});
    return typeof json === 'string' ? json : null;
  } catch {
    return null;
  }
}

/** Native answers are JSON objects; `ok: false` needs a string code, anything else is a success. */
export function decodeAnswer(raw: unknown): LiveOsAnswer {
  if (typeof raw !== 'string') return failure(LIVEOS_BAD_ANSWER);
  let value: unknown;
  try { value = JSON.parse(raw); } catch { return failure(LIVEOS_BAD_ANSWER); }
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return failure(LIVEOS_BAD_ANSWER);
  const record = value as Record<string, unknown>;
  if (record.ok === false) return failure(typeof record.code === 'string' && record.code ? record.code : LIVEOS_CALL_FAILED);
  return {...record, ok: true};
}

export function createLiveOs(native: LiveOsNative | null | undefined) {
  const sync = typeof native?.liveOsCall === 'function' ? native.liveOsCall.bind(native) : null;
  const async = typeof native?.liveOsCallAsync === 'function' ? native.liveOsCallAsync.bind(native) : null;
  return {
    /** Whether this runtime has the seam at all (not whether any call is registered: ask `liveos.status`). */
    available(): boolean {
      return sync !== null || async !== null;
    },
    /** Synchronous: for in-memory native handlers only. */
    call(name: string, args?: unknown): LiveOsAnswer {
      if (!sync) return failure(LIVEOS_UNAVAILABLE);
      const json = encode(args);
      if (json === null) return failure(LIVEOS_BAD_ARGS);
      try { return decodeAnswer(sync(name, json)); } catch { return failure(LIVEOS_CALL_FAILED); }
    },
    /** Runs the native handler off the JS thread. */
    async callAsync(name: string, args?: unknown): Promise<LiveOsAnswer> {
      if (!async) return failure(LIVEOS_UNAVAILABLE);
      const json = encode(args);
      if (json === null) return failure(LIVEOS_BAD_ARGS);
      try { return decodeAnswer(await async(name, json)); } catch { return failure(LIVEOS_CALL_FAILED); }
    },
  };
}

export type LiveOs = ReturnType<typeof createLiveOs>;
