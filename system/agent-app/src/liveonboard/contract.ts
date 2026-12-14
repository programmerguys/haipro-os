/** Per-user answers persist outside the JS runtime. Only Onboard.tsx defines their shape. */
export type Answers = Record<string, unknown>;

export type OnboardProps = {
  state: Answers;
  readonly revision?: number;
  save: (next: Answers) => boolean;
  enter: () => void;
  topInset: number;
  bottomInset: number;
};

export type Mount = {surfaceId: string; topInset?: number; bottomInset?: number};

export type OnboardNative = {
  onboardRead(): string;
  onboardSave(expectedRevision: number, json: string): string;
  onboardEnter(expectedRevision: number): Promise<string>;
  onboardSignal(surfaceId: string, status: 'ready' | 'fallback'): boolean;
};

type Snapshot = {revision: number; active: boolean; state: Answers};
type Result = {ok: false; code: string} | ({ok: true} & Snapshot);
function parse(raw: string): Result {
  const data = JSON.parse(raw);
  if (data?.ok === false && typeof data.code === 'string') return {ok: false, code: data.code};
  if (data?.ok !== true || !Number.isSafeInteger(data.revision) || data.revision < 0 ||
    typeof data.active !== 'boolean' || !data.state || typeof data.state !== 'object' || Array.isArray(data.state)) {
    throw new Error('Invalid onboarding state');
  }
  return data;
}

/** One writer per surface. Never advance over a newer answer or reset from another caller. */
export function bindOnboard(native: OnboardNative, render: (answers: Answers) => void, report: (code: string) => void) {
  function read(): Snapshot {
    const value = parse(native.onboardRead());
    if (!value.ok || !value.active) throw new Error('Onboarding unavailable');
    return value;
  }
  let snapshot = read();
  let entering = false;
  let closed = false;
  function reject(code: string): false {
    if (code === 'REVISION_CONFLICT') {
      snapshot = read();
      render(snapshot.state);
    }
    report(code);
    return false;
  }
  return {
    initial: snapshot.state,
    get revision() { return snapshot.revision; },
    save(state: Answers) {
      if (entering || closed) return false;
      try {
        const result = parse(native.onboardSave(snapshot.revision, JSON.stringify(state)));
        if (!result.ok) return reject(result.code);
        if (!result.active) return false;
        snapshot = result;
        render(result.state);
        return true;
      } catch { return reject('STATE_WRITE_FAILED'); }
    },
    async enter() {
      if (entering || closed) return;
      entering = true;
      try {
        const result = parse(await native.onboardEnter(snapshot.revision));
        if (!result.ok) reject(result.code);
        else if (result.active) reject('WRONG_STEP');
        else closed = true;
      } catch { reject('SETTINGS_WRITE_FAILED'); }
      finally { entering = false; }
    },
  };
}
