import assert from 'node:assert/strict';
import test from 'node:test';
import {accountsSummary, connectionChoices, connectionSummary, connectionWarnings} from './assistantConnection.ts';

const agyReady = {installed: true, state: 'ready', models: [{id: 'gemini-3.8-flash', name: 'Gemini 3.8 Flash'}, {id: 'gemini-4-pro', name: 'Gemini 4 Pro'}], efforts: []};
const connection = (patch = {}) => ({mode: 'agy_acp', model: 'gemini-4-pro', agy: agyReady, ...patch});

test('the only choices are the Gemini models the session offers', () => {
  const rows = connectionChoices(connection());
  assert.deepEqual(rows.map(row => row.key), ['agy:gemini-3.8-flash', 'agy:gemini-4-pro']);
  assert.deepEqual(rows.filter(row => row.selected).map(row => row.key), ['agy:gemini-4-pro']);
  assert.equal(rows[0].model, 'gemini-3.8-flash');
  assert.ok(rows.every(row => !/chatgpt|openai/i.test(`${row.title} ${row.sub}`)));
});

test('a profile that is not signed in leads to Accounts instead of switching', () => {
  const rows = connectionChoices(connection({model: '', agy: {installed: true, state: 'needs_login', models: []}}));
  assert.equal(rows.length, 1);
  assert.equal(rows[0].model, null);
  assert.match(rows[0].sub, /Sign in/);
  const missing = connectionChoices(connection({agy: {installed: false, state: 'agy_missing', models: []}}));
  assert.equal(missing[0].model, null);
  assert.match(missing[0].sub, /not installed/);
});

test('while the status loads, the current model stays visible and checked', () => {
  const rows = connectionChoices(connection({agy: {installed: true, state: 'checking', models: []}}));
  assert.deepEqual(rows.map(row => [row.key, row.selected]), [['agy:gemini-4-pro', true]]);
});

test('a model the session no longer offers is warned about', () => {
  assert.deepEqual(connectionWarnings(connection()), []);
  assert.equal(connectionWarnings(connection({model: 'gone'})).length, 1);
  assert.deepEqual(connectionWarnings(connection({model: 'gone', agy: {installed: true, state: 'checking', models: []}})), []);
});

test('summaries name Gemini', () => {
  assert.equal(connectionSummary('gemini-4-pro'), 'Gemini (Antigravity) · gemini-4-pro');
  assert.equal(connectionSummary(), 'Gemini (Antigravity)');
  assert.match(accountsSummary(true), /signed in/);
  assert.match(accountsSummary(false), /sign in/);
});
