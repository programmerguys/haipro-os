import assert from 'node:assert/strict';
import test from 'node:test';
import {acpLine, agyModel, agyModels, agyView, googleSignInPage} from './agyGemini.ts';
import {accountTextFor} from '../i18n/accounts.ts';

const base = {
  state: 'ready', checking: false, installed: true, binary: '/system_ext/bin/agy', version: 'agy 1.5.14',
  protocolVersion: 1, agentVersion: '1.5.14', loadSession: true, authMethods: ['oauth-personal'],
  models: ['gemini-3.8-flash', 'gemini-4-pro'],
  modelOptions: [{id: 'gemini-3.8-flash', name: 'Gemini 3.8 Flash'}, {id: 'gemini-4-pro', name: 'Gemini 4 Pro'}],
  efforts: ['low', 'medium', 'high'],
  effortOptions: [{id: 'low', name: 'Low'}, {id: 'medium', name: 'Medium'}, {id: 'high', name: 'High'}],
  currentModel: 'gemini-3.8-flash', currentEffort: 'medium',
  defaultModel: 'gemini-3.8-flash', plan: '', restingUntil: '', assistantModel: '', active: false,
  signIn: {phase: 'idle', url: '', error: ''},
};
const status = (patch = {}) => ({...base, ...patch, signIn: {...base.signIn, ...(patch.signIn ?? {})}});

test('only Google sign-in pages over https are opened', () => {
  assert.equal(googleSignInPage('https://accounts.google.com/o/oauth2/auth?x=1'), 'https://accounts.google.com/o/oauth2/auth?x=1');
  assert.equal(googleSignInPage('https://ACCOUNTS.GOOGLE.COM/o'), 'https://ACCOUNTS.GOOGLE.COM/o');
  assert.equal(googleSignInPage('http://accounts.google.com/o'), null);
  assert.equal(googleSignInPage('https://accounts.google.com.evil.example/o'), null);
  assert.equal(googleSignInPage('https://user@accounts.google.com/o'), null);
  assert.equal(googleSignInPage('https://evil.example/?u=https://accounts.google.com/'), null);
  assert.equal(googleSignInPage(''), null);
});

test('the card shows the trusted path, agy --version and the ACP negotiation', () => {
  const view = agyView(status());
  assert.equal(view.binary, '/system_ext/bin/agy');
  assert.equal(view.version, 'agy 1.5.14');
  assert.equal(view.acp, 'ACP v1 · agent 1.5.14 · session resume');
  assert.equal(acpLine(status({protocolVersion: -1})), '', 'no handshake yet');
  assert.equal(acpLine(status({loadSession: false, agentVersion: ''})), 'ACP v1');
});

test('models and thinking levels come from the ACP session', () => {
  const view = agyView(status());
  assert.deepEqual(view.models.map(model => model.name), ['Gemini 3.8 Flash', 'Gemini 4 Pro']);
  assert.deepEqual(view.efforts.map(effort => effort.id), ['low', 'medium', 'high']);
  // Older brokers sent ids only.
  assert.deepEqual(agyModels(status({modelOptions: undefined})), [{id: 'gemini-3.8-flash', name: 'gemini-3.8-flash'}, {id: 'gemini-4-pro', name: 'gemini-4-pro'}]);
  assert.deepEqual(agyView(status({effortOptions: undefined, efforts: ['x']})).efforts, [{id: 'x', name: 'x'}]);
});

test('a signed-in profile can switch the assistant to agy_acp; switching models while active is offered too', () => {
  const ready = agyView(status({plan: 'Google AI Pro'}));
  assert.equal(ready.summary, 'agyReadyPlan');
  assert.equal(ready.canUse, true);
  assert.equal(ready.canSignIn, false);
  assert.equal(ready.model, 'gemini-3.8-flash');
  const active = agyView(status({active: true, assistantModel: 'gemini-3.8-flash'}));
  assert.equal(active.summary, 'agyActive');
  assert.equal(active.canUse, false, 'already using this model');
  const other = agyView(status({active: true, assistantModel: 'gemini-3.8-flash'}), 'gemini-4-pro');
  assert.equal(other.model, 'gemini-4-pro');
  assert.equal(other.canUse, true, 'picking another offered model offers the switch');
});

test('missing agy, a missing sign-in and a running check say so and offer only what works', () => {
  const missing = agyView(status({installed: false, state: 'agy_missing'}));
  assert.equal(missing.summary, 'agyMissing');
  assert.equal(missing.canSignIn || missing.canUse, false);
  const login = agyView(status({state: 'needs_login', models: [], modelOptions: []}));
  assert.equal(login.summary, 'agyNeedsLogin');
  assert.equal(login.canSignIn, true);
  assert.equal(login.canUse, false);
  const broken = agyView(status({state: 'unavailable'}));
  assert.equal(broken.summary, 'agyUnavailable');
  assert.equal(broken.canSignIn, true, 'a failed handshake can retry the sign-in');
  const checking = agyView(status({state: 'needs_login', checking: true}));
  assert.equal(checking.summary, 'agyChecking');
  assert.equal(checking.canSignIn, false);
  assert.equal(agyView(status({state: 'checking'})).canUse, false);
});

test('a sign-in follows its phases and exposes the page only while agy waits for the code', () => {
  const starting = agyView(status({state: 'needs_login', signIn: {phase: 'starting'}}));
  assert.equal(starting.summary, 'agyStarting');
  assert.equal(starting.signingIn, true);
  assert.equal(starting.awaitingCode, false);
  const pending = agyView(status({state: 'needs_login', signIn: {phase: 'pending', url: 'https://accounts.google.com/o/oauth2/auth'}}));
  assert.equal(pending.summary, 'agyPending');
  assert.equal(pending.awaitingCode, true);
  assert.equal(pending.page, 'https://accounts.google.com/o/oauth2/auth');
  assert.equal(pending.canSignIn, false);
  const hidden = agyView(status({state: 'needs_login', signIn: {phase: 'pending', url: ''}}));
  assert.equal(hidden.awaitingCode, false, 'a caller without the challenge gets no page');
  const verifying = agyView(status({state: 'needs_login', signIn: {phase: 'verifying', url: 'https://accounts.google.com/x'}}));
  assert.equal(verifying.summary, 'agyVerifying');
  assert.equal(verifying.page, null);
  const failed = agyView(status({state: 'needs_login', signIn: {phase: 'failed', error: 'SIGN_IN_FAILED'}}));
  assert.equal(failed.summary, 'agyFailed');
  assert.equal(failed.canSignIn, true);
});

test('the switch picks the model in use, else agy default when offered, else the first offered', () => {
  assert.equal(agyModel(status()), 'gemini-3.8-flash');
  assert.equal(agyModel(status({models: ['gemini-4-pro'], modelOptions: [{id: 'gemini-4-pro', name: 'P'}]})), 'gemini-4-pro');
  assert.equal(agyModel(status({models: [], modelOptions: []})), 'gemini-3.8-flash');
  assert.equal(agyModel(status({active: true, assistantModel: 'gemini-4-pro'})), 'gemini-4-pro');
  assert.equal(agyModel(status(), 'not-offered'), 'gemini-3.8-flash', 'a pick outside the catalog is ignored');
});

test('every summary and card label has English and Chinese text, and none mentions Magpie', () => {
  const keys = ['agyMissing', 'agyChecking', 'agyNeedsLogin', 'agyReady', 'agyReadyPlan',
    'agyActive', 'agyUnavailable', 'agyStarting', 'agyPending', 'agyVerifying', 'agyFailed',
    'agyIntro', 'agyPath', 'agyVersion', 'agyAcp', 'agyModels', 'agyEfforts', 'agyNoModels', 'agyUse', 'errorAgyModel', 'errorAgyUntrusted'];
  for (const language of ['en', 'zh']) {
    const t = accountTextFor(language);
    for (const key of keys) {
      const text = t(key, {plan: 'P', value: 'V', model: 'M'});
      assert.ok(text.length > 0 && text !== key, `${language} ${key}`);
      if (key !== 'agyIntro') assert.ok(!/magpie/i.test(text), `${language} ${key} does not mention Magpie`);
    }
    assert.ok(/agy acp/.test(t('agyIntro')) && /Magpie/.test(t('agyIntro')), `${language} intro says it bypasses Magpie`);
  }
});
