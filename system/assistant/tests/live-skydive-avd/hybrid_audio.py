"""Synthesize the reusable, synthetic five-case script, never test answers or model choices."""
from pathlib import Path
import json
import os
import subprocess
import sys
import tempfile
import numpy as np

HERE=Path(__file__).resolve().parent
CHANGES={
    'cats':['把面板的主标题改成，年糕与汤圆。','只把面板上的主标题文字改成橙红色。'],
    'orbit':['请把面板的主标题改为，今晚的月亮。','把面板上主标题的字号加大四号。'],
    'mix':['把面板里每次调节的步长从十改成五。','把面板里恢复原色的按钮文字改为，回到海蓝。'],
    'bread':['把面板上面粉的调整步长从五十克改成二十五克。','把面板里重置按钮的文案改成，回到四百克。'],
    'bloom':['面板的标题请改成，阳台植物日记。','把面板主标题的文字颜色改成翠绿色。']
}


def pcm(phrase):
    with tempfile.TemporaryDirectory() as tmp:
        wave=Path(tmp)/'voice.aiff'
        subprocess.run(['/usr/bin/say','-v','Tingting (Chinese (China mainland))','-r','235',
                        '-o',wave,phrase],check=True,timeout=30)
        raw=subprocess.check_output(['ffmpeg','-nostdin','-loglevel','error','-i',wave,
                                     '-ar','48000','-ac','1','-f','s16le','-'],timeout=18)
        x=np.frombuffer(raw,dtype='<i2')
        end=((int(np.flatnonzero(abs(x.astype('int32'))>=104)[-1])+480)//480)*480
        if not 0<end<=1440000:
            raise ValueError('SPEECH_LENGTH')
        return x[:end].tobytes()


def build(folder):
    folder.mkdir(mode=0o700)
    plan=[]
    for item in json.loads((HERE/'loop-new-cases.json').read_text()):
        name=item['id']
        phrases=['请帮我新建一个全屏的手机桌面面板。'+item['request']]+CHANGES[name]
        for i,phrase in enumerate(phrases):
            data=pcm(phrase)
            clip=f'{name}-{i}.pcm'
            (folder/clip).write_bytes(data)
            print(clip,round(len(data)/96000,2),flush=True)
            plan.append(dict(case=name,title=item['title'],phrase=phrase,clip=clip))
    (folder/'plan.json').write_text(json.dumps(plan,ensure_ascii=False,indent=2))


if __name__=='__main__':
    os.umask(0o077)
    build(Path(sys.argv[1]))
