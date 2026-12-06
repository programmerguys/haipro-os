/**
 * The main assistant's connection as Taku AI settings show it. There is one runtime: Gemini
 * (Antigravity) run on the phone through `agy acp` with the user's Google subscription. The only
 * choice is which Gemini model the assistant uses. Pure view rules, shared by the settings screen
 * and its tests.
 */

export type ConnectionModel = {id: string; name?: string};

/** `manageSystemAi readConnection`: the broker's model connection view (`mode` is always `agy_acp`). */
export type AssistantConnection = {
  mode?: string;
  model: string;
  /** The Gemini lane's cached status. */
  agy?: {installed?: boolean; state?: string; models?: ConnectionModel[] | null; efforts?: ConnectionModel[] | null};
};

export type ConnectionChoice = {
  key: string;
  title: string;
  sub: string;
  selected: boolean;
  /** The Gemini model selecting this row switches to; null means "open Accounts to sign in first". */
  model: string | null;
};

export const AGY_MODE = 'agy_acp';
const SUB = 'Antigravity · Google subscription';

/** One line for the "Main assistant connection" row. */
export function connectionSummary(model = ''): string {
  return model ? `Gemini (Antigravity) · ${model}` : 'Gemini (Antigravity)';
}

/** The "Accounts" row: whether Gemini is signed in. */
export function accountsSummary(connected: boolean): string {
  return connected ? 'Gemini (Antigravity) · signed in' : 'Gemini (Antigravity) · sign in with Google';
}

/** The rows the connection page offers: one per Gemini model, or a sign-in row. */
export function connectionChoices(connection: AssistantConnection): ConnectionChoice[] {
  const agy = connection.agy;
  const models = agy?.models ?? [];
  if (agy?.installed && agy.state === 'ready' && models.length)
    return models.map(model => ({
      key: `agy:${model.id}`, title: `Gemini · ${model.name || model.id}`, sub: SUB,
      selected: connection.model === model.id, model: model.id,
    }));
  // Status still loading: the current model stays visible and checked.
  if (connection.model && agy?.state !== 'needs_login' && agy?.installed !== false)
    return [{key: `agy:${connection.model}`, title: `Gemini · ${connection.model}`, sub: SUB, selected: true, model: connection.model}];
  if (agy?.installed === false)
    return [{key: 'agy', title: 'Gemini (Antigravity)', sub: 'The Antigravity CLI (agy) is not installed on this phone', selected: false, model: null}];
  return [{key: 'agy', title: 'Gemini (Antigravity)',
    sub: agy?.state === 'checking' ? 'Checking the Google sign-in…' : 'Sign in with Google under Accounts', selected: false, model: null}];
}

/** A selected model the signed-in session no longer offers. */
export function connectionWarnings(connection: AssistantConnection): string[] {
  const models = connection.agy?.models ?? [];
  if (connection.agy?.state !== 'ready' || !models.length || !connection.model) return [];
  return models.some(model => model.id === connection.model)
    ? [] : ['The selected Gemini model is not offered right now. Pick another.'];
}
