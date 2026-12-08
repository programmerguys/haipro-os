/**
 * The phone's GitHub PR / review / CI watcher (broker GitHubPoller), as the settings page shows it. Gateway calls:
 *   github/status                         → GithubStatus (never the token, nor any part of it)
 *   github/config {enabled?, intervalSeconds?, pollNow?} → GithubStatus
 *   github/token/set (token only through the native credential field) → {configured: true}
 *   github/token/clear                    → {configured: false}
 * Free of React and React Native, so it runs in plain Node tests.
 */

export const MIN_GITHUB_INTERVAL = 120;
export const MAX_GITHUB_INTERVAL = 3600;
export const DEFAULT_GITHUB_INTERVAL = 300;
export const GITHUB_INTERVAL_PRESETS = [120, 300, 600, 1800] as const;

export interface GithubRepoStatus {
  repo: string;
  seeded: boolean;
  openPullRequests?: number;
  lastPolledAtMs?: number;
  lastEventAtMs?: number;
  nextAttemptAtMs?: number;
  failures?: number;
  lastError?: string;
}

export interface GithubStatus {
  enabled: boolean;
  tokenConfigured: boolean;
  polling: boolean;
  intervalSeconds: number;
  lastPollAtMs?: number;
  lastOutcome?: string;
  pausedUntilMs?: number;
  pauseReason?: string;
  rateLimit?: {limit?: number; remaining?: number; resetAt?: number};
  watchedRepos: GithubRepoStatus[];
}

const record = (value: unknown): Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
const count = (value: unknown): number | undefined =>
  typeof value === 'number' && Number.isInteger(value) && value >= 0 ? value : undefined;
const millis = (value: unknown): number | undefined => {
  const n = count(value);
  return n && n > 0 ? n : undefined;
};
const text = (value: unknown, max: number): string | undefined =>
  typeof value === 'string' && value.trim() ? value.trim().slice(0, max) : undefined;
const optional = <T>(key: string, value: T | undefined): Record<string, T> => value === undefined ? {} : {[key]: value};

/** Tolerates fields an older or partial answer leaves out; anything that looks like a token is never kept. */
export function parseGithubStatus(value: unknown): GithubStatus {
  const raw = record(value);
  const interval = count(raw.intervalSeconds) ?? DEFAULT_GITHUB_INTERVAL;
  const rate = record(raw.rateLimit);
  const repos = Array.isArray(raw.watchedRepos) ? raw.watchedRepos : [];
  return {
    enabled: raw.enabled !== false,
    tokenConfigured: raw.tokenConfigured === true,
    polling: raw.polling === true,
    intervalSeconds: Math.min(MAX_GITHUB_INTERVAL, Math.max(MIN_GITHUB_INTERVAL, interval)),
    ...optional('lastPollAtMs', millis(raw.lastPollAtMs)),
    ...optional('lastOutcome', text(raw.lastOutcome, 40)),
    ...optional('pausedUntilMs', millis(raw.pausedUntilMs)),
    ...optional('pauseReason', text(raw.pauseReason, 40)),
    ...(raw.rateLimit !== undefined ? {rateLimit: {
      ...optional('limit', count(rate.limit)), ...optional('remaining', count(rate.remaining)), ...optional('resetAt', millis(rate.resetAt)),
    }} : {}),
    watchedRepos: repos.slice(0, 200).map(item => {
      const row = record(item);
      return {
        repo: text(row.repo, 140) ?? '',
        seeded: row.seeded === true,
        ...optional('openPullRequests', count(row.openPullRequests)),
        ...optional('lastPolledAtMs', millis(row.lastPolledAtMs)),
        ...optional('lastEventAtMs', millis(row.lastEventAtMs)),
        ...optional('nextAttemptAtMs', millis(row.nextAttemptAtMs)),
        ...optional('failures', count(row.failures)),
        ...optional('lastError', text(row.lastError, 40)),
      };
    }).filter(row => row.repo),
  };
}

/** What the settings entry's subtitle says, in order of what needs the owner most. */
export type GithubSummaryKey = 'summaryNoToken' | 'summaryOff' | 'summaryPaused' | 'summaryUnauthorized' | 'summaryNoRepos' | 'summaryWatching';

export function githubSummary(status: GithubStatus, now: number): GithubSummaryKey {
  if (!status.tokenConfigured) return 'summaryNoToken';
  if (!status.enabled) return 'summaryOff';
  if (status.pausedUntilMs && status.pausedUntilMs > now) return status.pauseReason === 'unauthorized' ? 'summaryUnauthorized' : 'summaryPaused';
  if (status.watchedRepos.length === 0) return 'summaryNoRepos';
  return 'summaryWatching';
}

/** A repository row's problem as an i18n key, or null when it is fine. */
export function repoProblem(row: GithubRepoStatus): 'repoNetwork' | 'repoNotFound' | 'repoForbidden' | 'repoServer' | 'repoError' | null {
  if (!row.failures) return null;
  const code = row.lastError ?? '';
  if (code === 'NETWORK') return 'repoNetwork';
  if (code === 'NOT_FOUND') return 'repoNotFound';
  if (code === 'FORBIDDEN') return 'repoForbidden';
  if (code.startsWith('SERVER_')) return 'repoServer';
  return 'repoError';
}

/** "5m" / "5 分钟" style interval label. */
export function intervalLabel(seconds: number, language: 'en' | 'zh'): string {
  const minutes = Math.round(seconds / 60);
  if (minutes >= 60 && minutes % 60 === 0) return language === 'zh' ? `${minutes / 60} 小时` : `${minutes / 60}h`;
  return language === 'zh' ? `${minutes} 分钟` : `${minutes}m`;
}
