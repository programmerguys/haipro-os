/**
 * Gemini for the main assistant, direct: Taku runs Google's Antigravity CLI from a trusted system
 * path in its default ACP mode (`agy acp`), with its own Google sign-in in a private profile. No
 * Magpie or Codex is involved in this lane. This is the view of `accounts/agyRead` the Accounts page
 * shows; the broker owns the state.
 */

/** A model or thought level the ACP session offered. */
export type AgyOption = {id: string; name: string};

/** `accounts/agy*` reply. `signIn.url` is present only while a sign-in waits for its code. */
export type AgyStatus = {
  state: 'agy_missing' | 'checking' | 'ready' | 'needs_login' | 'unavailable' | string;
  checking: boolean;
  installed: boolean;
  /** The trusted executable Taku runs (`/system_ext/bin/agy` or the root-only development install). */
  binary?: string;
  /** `agy --version`. */
  version?: string;
  protocolVersion?: number;
  agentVersion?: string;
  loadSession?: boolean;
  authMethods?: string[];
  models: string[];
  modelOptions?: AgyOption[];
  efforts?: string[];
  effortOptions?: AgyOption[];
  currentModel?: string;
  currentEffort?: string;
  defaultModel: string;
  plan: string;
  restingUntil: string;
  assistantModel: string;
  /** The main assistant's default connection is `agy_acp`. */
  active: boolean;
  signIn: {phase: 'idle' | 'starting' | 'pending' | 'verifying' | 'done' | 'failed' | 'cancelled' | string; url: string; error: string};
};

export type AgySummaryKey =
  | 'agyMissing' | 'agyChecking' | 'agyNeedsLogin'
  | 'agyReady' | 'agyReadyPlan' | 'agyActive' | 'agyUnavailable' | 'agyStarting' | 'agyPending' | 'agyVerifying' | 'agyFailed';

export type AgyView = {
  summary: AgySummaryKey;
  plan: string;
  /** A sign-in is running; the screen follows it closely and keeps screenshots out. */
  signingIn: boolean;
  /** Google's page is ready and agy waits for the code it shows. */
  awaitingCode: boolean;
  page: string | null;
  canSignIn: boolean;
  canUse: boolean;
  active: boolean;
  /** The model the "Use" button switches to. */
  model: string;
  /** Models and thought levels from the ACP session, for display and selection. */
  models: AgyOption[];
  efforts: AgyOption[];
  /** Read-only facts: trusted path, `agy --version`, ACP negotiation. */
  binary: string;
  version: string;
  acp: string;
  restingUntil: string;
};

const signInHosts = ['accounts.google.com'];

/** Google's sign-in page, or null for anything else (another host, plain http, userinfo). */
export function googleSignInPage(url: string): string | null {
  const match = /^https:\/\/([^/?#@]+)(?:[/?#]|$)/.exec(url);
  return match && signInHosts.includes(match[1].toLowerCase()) ? url : null;
}

/** The models the session offered, as options (older brokers only sent ids). */
export function agyModels(status: AgyStatus): AgyOption[] {
  if (status.modelOptions?.length) return status.modelOptions;
  return status.models.map(id => ({id, name: id}));
}

/** The model the assistant would switch to: the one in use, else agy's default when offered, else its first. */
export function agyModel(status: AgyStatus, picked?: string): string {
  const offered = agyModels(status).map(model => model.id);
  if (picked && (!offered.length || offered.includes(picked))) return picked;
  if (status.active && status.assistantModel && (!offered.length || offered.includes(status.assistantModel))) return status.assistantModel;
  if (!offered.length || offered.includes(status.defaultModel)) return status.defaultModel;
  return offered[0];
}

/** One line describing the ACP handshake, or '' before the first one. */
export function acpLine(status: AgyStatus): string {
  if (!status.protocolVersion || status.protocolVersion < 0) return '';
  const parts = [`ACP v${status.protocolVersion}`];
  if (status.agentVersion) parts.push(`agent ${status.agentVersion}`);
  if (status.loadSession) parts.push('session resume');
  return parts.join(' · ');
}

export function agyView(status: AgyStatus, picked?: string): AgyView {
  const phase = status.signIn?.phase ?? 'idle';
  const signingIn = ['starting', 'pending', 'verifying'].includes(phase);
  const page = phase === 'pending' ? googleSignInPage(status.signIn.url) : null;
  const summary: AgySummaryKey = !status.installed ? 'agyMissing'
    : phase === 'starting' ? 'agyStarting'
      : phase === 'pending' ? 'agyPending'
        : phase === 'verifying' ? 'agyVerifying'
          : status.state === 'checking' || status.checking ? 'agyChecking'
            : status.state === 'needs_login' ? phase === 'failed' ? 'agyFailed' : 'agyNeedsLogin'
              : status.state === 'ready' ? status.active ? 'agyActive' : status.plan ? 'agyReadyPlan' : 'agyReady'
                : 'agyUnavailable';
  const settled = status.installed && !signingIn && !status.checking;
  const model = agyModel(status, picked);
  return {
    summary,
    plan: status.plan,
    signingIn,
    awaitingCode: page !== null,
    page,
    canSignIn: settled && (status.state === 'needs_login' || status.state === 'unavailable'),
    // Using a different model while already active is a switch too.
    canUse: settled && status.state === 'ready' && (!status.active || model !== status.assistantModel),
    active: status.active,
    model,
    models: agyModels(status),
    efforts: status.effortOptions?.length ? status.effortOptions : (status.efforts ?? []).map(id => ({id, name: id})),
    binary: status.binary ?? '',
    version: status.version ?? '',
    acp: acpLine(status),
    restingUntil: status.restingUntil,
  };
}
