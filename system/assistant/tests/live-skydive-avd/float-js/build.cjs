// The cached Metro prefix contains RN, the controlled component library, host chrome and instrumentation.
'use strict';
process.env.NODE_ENV = process.env.BABEL_ENV = 'production';
process.env.CI='1';
const fs=require('node:fs'),path=require('node:path');
const app=path.resolve(__dirname,'../../../../agent-app');
const req=require('node:module').createRequire(path.join(app,'package.json'));
const modules=path.dirname(path.dirname(req.resolve('react-native/package.json')));
const metro=req('metro'),output=req('metro/private/shared/output/bundle');
const rn=req('@react-native/metro-config'),{FileStore}=req('metro-cache');
async function build(){
  const out=path.resolve(process.argv[2]);
  const root=path.join(out,'runtime');
  fs.mkdirSync(root,{recursive:true,mode:0o700});
  for (const name of ['index.js','plot.js','candles.js','controls.js','readouts.js','discovery.js','transitions.js','tools.js','panel-kit.js','components.json']) {
    fs.copyFileSync(path.join(__dirname,name),path.join(root,name));
  }
  const config=metro.mergeConfig(rn.getDefaultConfig(root),{
    projectRoot:root,watchFolders:[root,modules],
    resolver:{useWatchman:false,nodeModulesPaths:[modules]},
    fileMapCacheDirectory:out,cacheStores:[new FileStore({root:path.join(out,'cache')})],
    maxWorkers:2,reporter:{update(){}}
  });
  const bundler=await metro.runMetro(config,{watch:false,waitForBundler:true});
  try {
    const {code}=await output.build(bundler,{entryFile:'index.js',platform:'android',dev:false,minify:true,inlineSourceMap:false,runModule:true});
    if(!['__liveFloatRegister','__liveFloatStart','__liveFloatMount','__liveFloatFail'].every(name=>code.includes(name)) || code.includes('/Users/'))throw Error('Bad Metro prefix');
    const target=path.join(out,'prefix.js');
    fs.writeFileSync(target,code+'\n',{mode:0o600});
    console.log('native runtime ready',Buffer.byteLength(code));
  }finally{await bundler.end()}
}
build().catch(e=>{console.error(e.message);process.exitCode=1});
