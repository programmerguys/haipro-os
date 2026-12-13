#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise the runner protocol against local, real GGUF weights. No adb or network."""
import argparse
import json
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('runner')
parser.add_argument('model')
args = parser.parse_args()
command = [args.runner, '-m', args.model, '-c', '4096', '-t', '4']
secret = 'PROBE-NOT-FOR-LOGS'
prompt = f'<|im_start|>user\n{secret} Reply with 5.<|im_end|>\n<|im_start|>assistant\n'
constraint = 'root ::= [0-9]'
single = 'root ::= "ab34XY"'
tool = r'root ::= "{\"op\":\"" ("read" | "check") "\"}"'


def request(**kwargs):
    return json.dumps(dict(prompt=prompt) | kwargs)


cases = [
    request(grammar=constraint),
    request(grammar=single, stop=['34X']),
    request(grammar=tool),
    request(grammar=constraint, reset=True),
    request(grammar='root ::= "aaaa" "bbbb" "cccc"', max_tokens=1),
    request(grammar='broken grammar ' + secret),
    request(grammar=constraint),
    '{"prompt":',
    request(max_tokens=0),
    request(stop=['']),
    request(pc=secret),
    request(prompt=' hello' * 5000),
    'x' * 1048577,
    request(prompt=prompt + ' hello' * 530, grammar=single),
    request(prompt=prompt + ' hello' * 550, grammar=single),
    request(prompt=prompt + ' hello' * 530, grammar=single),
]
done = subprocess.run(command + ['--jsonl'], input='\n'.join(cases) + '\n',
                      text=True, capture_output=True, timeout=240)
assert done.returncode == 0 and not done.stderr and secret not in done.stdout
answers = [json.loads(row) for row in done.stdout.splitlines()]
assert len(answers) == len(cases)
for answer in answers:
    if answer['ok']:
        assert answer['prompt_tokens'] > answer['cached_tokens'] >= 0
        assert answer['completion_tokens'] > 0
        assert all(answer[key] >= 0 for key in ('prefill_ms', 'decode_ms', 'elapsed_ms'))
assert answers[0]['text'].isdigit() and answers[0]['finish_reason'] == 'eog'
assert answers[1]['text'] == 'ab' and answers[1]['finish_reason'] == 'stop'
assert answers[1]['cached_tokens'] == answers[0]['prompt_tokens'] - 1
assert json.loads(answers[2]['text'])['op'] in ['check', 'read']
assert answers[3]['cached_tokens'] == 0 and answers[3]['text'] == answers[0]['text']
assert answers[4]['completion_tokens'] == 1 and answers[4]['finish_reason'] == 'length'
assert answers[5] == {'ok': False, 'error': 'INVALID_GRAMMAR'}
assert answers[6]['cached_tokens'] == 0 and answers[6]['text'] == answers[0]['text']
errors = ['INVALID_REQUEST', 'INVALID_ARGUMENT', 'INVALID_STOP',
          'INVALID_ARGUMENT', 'CONTEXT_LIMIT', 'INPUT_TOO_LARGE']
for i, code in enumerate(errors, 7):
    assert answers[i] == {'ok': False, 'error': code}
assert answers[13]['cached_tokens'] == 0
assert answers[14]['cached_tokens'] >= 512 and answers[15]['cached_tokens'] >= 512
assert answers[13]['text'] == answers[14]['text'] == answers[15]['text'] == 'ab34XY'
raw = subprocess.run(command + ['--stop', 'ab', '--grammar-file', '/dev/null'],
                     input=prompt, capture_output=True, text=True, timeout=20)
assert raw.returncode != 0 and secret not in raw.stdout and not raw.stderr
print('Passed 16 local GGUF JSONL requests and an invalid grammar-file test.')
