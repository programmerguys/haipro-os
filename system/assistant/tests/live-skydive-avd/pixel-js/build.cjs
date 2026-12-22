// SPDX-License-Identifier: Apache-2.0
'use strict';
process.env.NODE_ENV = 'production';
process.env.BABEL_ENV = 'production';
process.env.CI = '1';
const fs = require('node:fs');
const path = require('node:path');
const {createRequire} = require('node:module');
const {createHash} = require('node:crypto');
const app = path.resolve(__dirname, '../../../../agent-app');
const req = createRequire(path.join(app, 'package.json'));
const modules = path.dirname(path.dirname(req.resolve('react-native/package.json')));
const metro = req('metro');
const output = req('metro/private/shared/output/bundle');
const rn = req('@react-native/metro-config');
const {FileStore} = req('metro-cache');
const {createChecker} = req('./scripts/live-check-worker.cjs');
const sha = input => createHash('sha256').update(input).digest('hex');
const SC = path.resolve(process.env.HOME, 'haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop');
const dir = path.join(SC, 'pixel-qa/js-build');
const root = path.join(dir, 'project');
fs.mkdirSync(root, {recursive: true});
const copy = (source, name) => {
  const dst = path.join(root, name);
  fs.mkdirSync(path.dirname(dst), {recursive: true});
  fs.copyFileSync(source, dst);
};

function inputs(args) {
  if (args.length) return args.map(s => {
    const m = /^([a-z0-9_-]+)=(.+)$/i.exec(s);
    if (!m) throw new Error('Expected stage=source.tsx');
    return [m[1],path.resolve(m[2])];
  });
  return [
    ['blank', path.resolve(__dirname, '../empty.tsx.inc')],
    ...['01','02','03'].map(n => [n, path.join(SC,'pomo-09',n,'ready.tsx')]),
    ['04',path.join(SC,'pomo-09-reviewed/ready.tsx')],
  ];
}

async function main() {
  const list = inputs(process.argv.slice(2));
  const check = createChecker(app);
  copy(path.join(__dirname,'livekit.ts'), 'livekit.ts');
  copy(path.join(__dirname,'locale.ts'), 'locale.ts');
  for (const file of ['livekit/core.tsx','livekit/time.ts','livekit/useElapsed.ts','livekit/readability.ts',
      'liveshell/designTokens.ts','ui/tokens.ts','i18n/index.ts','chat/useMotionAllowed.ts']) {
    copy(path.join(app,'src',file), file);
  }
  const seen = new Set();
  for (const [stage,src] of list) {
    if (seen.has(stage)) throw new Error('Duplicate stage');
    seen.add(stage);
    const text = fs.readFileSync(src,'utf8');
    const issue = check(text);
    if (issue) throw new Error('Rejected '+stage+': '+issue);
    copy(src, stage+'/Desktop.tsx');
    copy(path.join(__dirname, 'Stage.tsx'), stage+'/index.tsx');
    copy(path.join(app, 'src/livehome/desktopContract.ts'), stage+'/desktopContract.ts');
  }
  const config = metro.mergeConfig(rn.getDefaultConfig(root), {
    projectRoot: root,
    watchFolders: [root,modules],
    resolver: {
      useWatchman: false,
      nodeModulesPaths: [modules],
      resolveRequest(context, name, platform) {
        if (name === 'expo-localization' && context.originModulePath === path.join(root,'livekit/core.tsx')) {
          return {type:'sourceFile',filePath:path.join(root,'locale.ts')};
        }
        return context.resolveRequest(context,name,platform);
      },
    },
    fileMapCacheDirectory: dir,
    cacheStores:[new FileStore({root:path.join(dir,'cache')})],
    maxWorkers: 3,
    reporter: {update(){}},
  });
  const server = await metro.runMetro(config,{watch:false,waitForBundler:true});
  try {
    for (const [stage,src] of list) {
      const t=Date.now();
      const {code} = await output.build(server,{
        dev:false,entryFile:stage+'/index.tsx',minify:true,platform:'android',
        inlineSourceMap:false,runModule:true,
      });
      if (!code.includes('LiveStage') || !code.includes('StageStore') ||
          !code.includes('__DEV__=false') || code.includes('/Users/')) {
        throw new Error('Invalid release payload: '+stage);
      }
      const source = fs.readFileSync(src);
      if (!source.equals(fs.readFileSync(path.join(root,stage,'Desktop.tsx')))) {
        throw new Error('Source changed');
      }
      const filename=path.join(dir,stage+'.js');
      const meta={stage,sha256:sha(code),sourceSha256:sha(source),
        bytes:Buffer.byteLength(code),reactNative:req('react-native/package.json').version,
        metro:req('metro/package.json').version};
      fs.writeFileSync(filename+'.tmp',code);
      fs.renameSync(filename+'.tmp',filename);
      fs.writeFileSync(path.join(dir,stage+'.json'),JSON.stringify(meta,null,2)+'\n');
      console.log(stage,meta.bytes, Date.now()-t+'ms',meta.sha256.slice(0,12));
    }
  } finally {
    await server.end();
  }
}
main().catch(e=>{console.error(e.stack);process.exitCode=1;});
