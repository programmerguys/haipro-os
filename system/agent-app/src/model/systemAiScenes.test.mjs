import assert from 'node:assert/strict';
import test from 'node:test';
import {modelLabel, sceneModels, sceneView} from './systemAiScenes.ts';

const models = [
  {id: 'gemini-4-neon', name: 'Gemini 4 Neon', kind: 'generation', textInput: true, imageInput: true},
  {id: 'gemini-text', name: 'Gemini Text', kind: 'generation', textInput: true, imageInput: false},
];

test('image scenes only offer models that accept images', () => {
  assert.deepEqual(sceneModels('screen', models).map(model => model.id), ['gemini-4-neon']);
  assert.deepEqual(sceneModels('ime.vision', models).map(model => model.id), ['gemini-4-neon']);
  assert.deepEqual(sceneModels('memory.text', models).map(model => model.id), ['gemini-4-neon', 'gemini-text']);
});

test('an empty scene binding follows the default model', () => {
  assert.deepEqual(sceneView('memory.text', {'memory.text': ''}, 'gemini-4-neon', models), {kind: 'default', model: 'gemini-4-neon'});
  assert.deepEqual(sceneView('memory.text', undefined, 'gemini-4-neon', models), {kind: 'default', model: 'gemini-4-neon'});
});

test('a chosen model is flagged when the catalog no longer offers it for the scene', () => {
  assert.deepEqual(sceneView('memory.text', {'memory.text': 'gemini-text'}, 'gemini-4-neon', models), {kind: 'chosen', model: 'gemini-text', available: true});
  assert.equal(sceneView('screen', {screen: 'gemini-text'}, 'gemini-4-neon', models).available, false);
  assert.equal(sceneView('screen', {screen: 'gemini-text'}, 'gemini-4-neon', []).available, true, 'an empty catalog is not proof');
});

test('labels prefer the catalog name', () => {
  assert.equal(modelLabel('gemini-4-neon', models), 'Gemini 4 Neon');
  assert.equal(modelLabel('unknown-id', models), 'unknown-id');
});
