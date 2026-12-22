import path from 'node:path';
import {fileURLToPath} from 'node:url';
import ts from 'typescript';

const root = fileURLToPath(new URL('../../', import.meta.url));
export const targets={
  home:['livehome/GeneratedDesktop','livehome/GeneratedDesktop'],
  onboarding:['liveonboard/Onboard','liveonboard/Onboard'],
  controls:['livemdx/Controls','liveshell/LiveControlCenterRoot'],
  lock:['livemdx/Lock','liveapps/LiveLockCanvasRoot'],
  application:['livemdx/SysApps','liveapps/LiveSysAppsRoot'],
  assistant:['livemdx/Chat','screens/AgentScreen'],
  minusone:['livemdx/MinusOne','minusone/MinusOneFeedRoot'],
};

// Resolve each document from its shipping path in memory. Include the parent
// root in the program so a mismatched host contract fails before any cut.
export function checkDocuments(entries) {
  const files = new Map(), roots = [];
  for (const [surface, source] of entries) {
    if (!Object.hasOwn(targets,surface)) throw new Error('MDX_TARGET');
    const [leaf, parent] = targets[surface].map(f=>path.resolve(root,'src',f+'.tsx'));
    files.set(leaf,source);
    roots.push(parent);
  }
  const config=ts.readConfigFile(path.join(root,'tsconfig.json'), ts.sys.readFile);
  if (config.error) throw new Error('MDX_CONFIG');
  const {options}=ts.parseJsonConfigFileContent(config.config,ts.sys,root,{noEmit:true});
  const host=ts.createCompilerHost(options), {readFile,fileExists}=host;
  host.readFile=file=>files.get(file)??readFile(file);
  host.fileExists=file=>files.has(file)||fileExists(file);
  const program=ts.createProgram(roots,options,host);
  for (const f of files.keys()) if (program.getSourceFile(f)?.text!==files.get(f)) throw new Error('MDX_UNBOUND');
  const diagnostics=ts.getPreEmitDiagnostics(program);
  return diagnostics.slice(0,4).map(d=>{
    const p=d.file && d.start!=null && files.has(d.file.fileName)
      ? d.file.getLineAndCharacterOfPosition(d.start) : null;
    const source=p ? d.file.text.slice(d.start,d.start+Math.min(44,d.length??0)) : '';
    const key=/^[a-zA-Z_$][\w$]{0,43}$/.test(source) ? ' '+source : '';
    return 'TS'+d.code+(p?' L'+(p.line+1)+':'+(p.character+1):'')+key;
  }).join(' / ');
}
