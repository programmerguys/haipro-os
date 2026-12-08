import test from 'node:test';
import assert from 'node:assert/strict';
import {githubSummary, intervalLabel, parseGithubStatus, repoProblem} from './githubPoller.ts';
import {githubTextFor} from '../i18n/github.ts';

test('parseGithubStatus tolerates partial answers and keeps only what the page shows', () => {
  const empty = parseGithubStatus(null);
  assert.deepEqual(empty, {enabled: true, tokenConfigured: false, polling: false, intervalSeconds: 300, watchedRepos: []});
  const full = parseGithubStatus({
    ok: true, enabled: true, tokenConfigured: true, polling: true, intervalSeconds: 9999, lastPollAtMs: 10, lastOutcome: 'ok',
    pausedUntilMs: 50, pauseReason: 'rate_limited', rateLimit: {limit: 5000, remaining: 4900, resetAt: 99, token: 'ghp_x'},
    watchedRepos: [{repo: 'owner/app', seeded: true, openPullRequests: 3, failures: 2, lastError: 'NETWORK'}, {repo: ''}, 'junk'],
    token: 'ghp_shouldNeverBeKept',
  });
  assert.equal(full.intervalSeconds, 3600, 'clamped to the allowed range');
  assert.deepEqual(full.rateLimit, {limit: 5000, remaining: 4900, resetAt: 99});
  assert.equal(full.watchedRepos.length, 1);
  assert.ok(!JSON.stringify(full).includes('ghp_'), 'nothing token-like survives parsing');
  assert.equal(repoProblem(full.watchedRepos[0]), 'repoNetwork');
  assert.equal(repoProblem({repo: 'a/b', seeded: true}), null);
  assert.equal(repoProblem({repo: 'a/b', seeded: true, failures: 1, lastError: 'SERVER_502'}), 'repoServer');
  assert.equal(repoProblem({repo: 'a/b', seeded: true, failures: 1, lastError: 'NOT_FOUND'}), 'repoNotFound');
});

test('githubSummary orders what needs the owner first, in both languages', () => {
  const base = parseGithubStatus({enabled: true, tokenConfigured: true, watchedRepos: [{repo: 'o/r', seeded: true}]});
  assert.equal(githubSummary({...base, tokenConfigured: false}, 0), 'summaryNoToken');
  assert.equal(githubSummary({...base, enabled: false}, 0), 'summaryOff');
  assert.equal(githubSummary({...base, pausedUntilMs: 100, pauseReason: 'unauthorized'}, 0), 'summaryUnauthorized');
  assert.equal(githubSummary({...base, pausedUntilMs: 100, pauseReason: 'rate_limited'}, 0), 'summaryPaused');
  assert.equal(githubSummary({...base, pausedUntilMs: 100, pauseReason: 'rate_limited'}, 200), 'summaryWatching');
  assert.equal(githubSummary({...base, watchedRepos: []}, 0), 'summaryNoRepos');
  const en = githubTextFor('en'), zh = githubTextFor('zh');
  assert.equal(en('summaryWatching', {count: 3}), 'Watching 3 repositories');
  assert.equal(zh('summaryWatching', {count: 3}), '正在监听 3 个仓库');
  assert.equal(zh('title'), 'GitHub 轮询与只读 PAT');
  assert.equal(intervalLabel(300, 'en'), '5m');
  assert.equal(intervalLabel(3600, 'zh'), '1 小时');
});
