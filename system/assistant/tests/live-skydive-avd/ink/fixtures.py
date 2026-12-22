"""Copy only proven drawing commands and their visible test image to the asset pack."""
from pathlib import Path
import sys,hashlib,json
root=Path(sys.argv[1])
dest=Path(sys.argv[2])
for i,sha in enumerate((
'efa61036a2fd19d44f69d3ff4ac5a526d53cd1ee380b2d6a617eae39f94609a5',
'2d03aad467f1f3fe8a178da2eb1d034db9b792738bdd31ee27fc97b4e1a98344',
'06a922fbf3edba3730d640e4d8a6635d636a1a920f6948c5c0d554fbc6b9ead5'),1):
    name=f'ink-{i:02d}'
    data=(root/name/'report.json').read_bytes()
    if hashlib.sha256(data).hexdigest()!=sha:raise ValueError(name)
    r=json.loads(data)
    cmds=[e['data'] for e in r['events'] if e['type']=='INK_COMMAND']
    if not r['complete'] or not all(c['type'] in ('computer.ink','computer.annotations.clear') for c in cmds):
        raise ValueError('Unexpected drawing')
    (dest/(name+'.json')).write_text(json.dumps(cmds,ensure_ascii=False))
    (dest/(name+'.png')).write_bytes((root/name/'input.png').read_bytes())
