import assert from 'node:assert/strict';
import test from 'node:test';
import {readableInk} from './readability.ts';
test('custom action fills cannot hide the built-in label', () => {
  assert.equal(readableInk('#111', '#171719'), '#FFFFFF');
  assert.equal(readableInk('#FFFFFF', '#FF713E'), '#000000');
  assert.equal(readableInk('#FFFFFF', '#ffffff'), '#000000');
  assert.equal(readableInk('#FAFAFA', '#29292C'), '#FAFAFA');
  assert.equal(readableInk('#111', 'transparent'), '#111');
});
