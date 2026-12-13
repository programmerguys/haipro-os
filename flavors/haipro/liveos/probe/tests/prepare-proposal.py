#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Assemble an offline, no-publish replay using archived synthetic inputs only."""
import hashlib
import json
from pathlib import Path

root = Path(__file__).resolve().parents[5]
evidence = root / 'evidence/live-os/autonomy/dev7'
diagnosis = json.loads((evidence/'observed/isolated.json').read_text())
issued = json.loads((evidence/'observed/turn.json').read_text())['trace']['steps']
path = issued[8]['path']
if path != 'src/components/AgentChatScreen.tsx':
    raise ValueError('unexpected source')
original = (root/'system/agent-app'/path).read_text()
sha = lambda text: hashlib.sha256(text.encode()).hexdigest()
needle = 'setAttachMenu(attachMenu === props.draftSessionId ? null : props.draftSessionId)'
if original.count(needle)!=1 or sha(original.replace(needle,diagnosis['body'])) != issued[8]['draftSha256']:
    raise ValueError('unrecognized historical change')
fixture, sep, _ = diagnosis['setup'].partition('\n;globalThis.observed=')
if not sep or sha(diagnosis['body']) != issued[9]['bodySha256']:
    raise ValueError('unrecognized fixture')
print(json.dumps(dict(path=path, before=needle, line=original[:original.index(needle)].count('\n')+1,
      sha256=sha(original), body=diagnosis['body'], setup=fixture, check=diagnosis['check'],
      independent=diagnosis['independentDiagnostics']['selectedTextReplaced']['assertion']),
      ensure_ascii=False,separators=(',',':')))
