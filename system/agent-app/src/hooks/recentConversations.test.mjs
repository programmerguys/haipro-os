import test from 'node:test';
import assert from 'node:assert/strict';
import {RECENT_CONVERSATIONS, cachedConversationRows, createRecentConversations, rememberConversation} from './recentConversations.ts';

const view = (id, ids) => ({id, blocks: ids.map(block => ({id: block}))});

test('a reopened conversation shows its last seen rows while its first read is pending', () => {
  const recent = createRecentConversations();
  rememberConversation(recent, 'a', view('a', ['a1', 'a2']));
  const rows = cachedConversationRows(recent, {selected: 'a', session: null, loading: true, failed: false});
  assert.deepEqual(rows.map(block => block.id), ['a1', 'a2']);
  // The read landed: the authoritative session takes over.
  assert.equal(cachedConversationRows(recent, {selected: 'a', session: view('a', ['a1']), loading: false, failed: false}), null);
});

test('remembered rows never stand in for a failed or settled read, or another conversation', () => {
  const recent = createRecentConversations();
  rememberConversation(recent, 'a', view('a', ['a1']));
  assert.equal(cachedConversationRows(recent, {selected: 'a', session: null, loading: true, failed: true}), null);
  assert.equal(cachedConversationRows(recent, {selected: 'a', session: null, loading: false, failed: false}), null);
  assert.equal(cachedConversationRows(recent, {selected: 'b', session: null, loading: true, failed: false}), null);
  assert.equal(cachedConversationRows(recent, {selected: '', session: null, loading: true, failed: false}), null);
});

test('only the selected conversation\'s non-empty rows are remembered, for the most recent ones', () => {
  const recent = createRecentConversations();
  rememberConversation(recent, 'a', view('b', ['b1']));
  rememberConversation(recent, 'a', view('a', []));
  rememberConversation(recent, 'a', null);
  assert.equal(recent.size, 0);
  assert.equal(RECENT_CONVERSATIONS, 30);
  for (let i = 0; i <= RECENT_CONVERSATIONS; i += 1) rememberConversation(recent, `t${i}`, view(`t${i}`, ['x']));
  assert.equal(recent.size, RECENT_CONVERSATIONS);
  assert.equal(recent.get('t0'), undefined);
});
