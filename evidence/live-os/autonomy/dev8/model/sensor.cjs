// Static TypeScript analysis only. No generated code is evaluated or emitted.
const fs = require("node:fs"), path = require("node:path");
const dir = path.resolve("out/dev8/evaluation");
const ts = require(path.resolve("system/agent-app/node_modules/typescript"));
const safe = path.resolve("system/agent-app/node_modules/typescript/lib");
const audit = JSON.parse(fs.readFileSync(path.join(dir,"generations.json")));
function inspect(body) {
  const text = 'function panel(readings:readonly (number|null)[],tray:{clear():void;save(value:number):void}) { return () => ' + body + '; }\n';
  const file = path.join(dir,"SensorAudit.ts");
  const config = {target:ts.ScriptTarget.ES2022, module:ts.ModuleKind.ESNext, lib:["lib.es2022.d.ts"], types:[], noResolve:true, noEmit:true, strict:true,skipLibCheck:true};
  const disk = ts.createCompilerHost(config);
  const allow = f => path.dirname(path.resolve(f))===safe && /^lib\.[a-z0-9.]+\.d\.ts$/.test(path.basename(f));
  const host = {...disk,
    readFile(f) { return f===file ? text : allow(f) ? disk.readFile(f) : undefined; },
    fileExists(f) { return f===file || allow(f) && disk.fileExists(f); },
    getSourceFile(f,opts) { const content = host.readFile(f); return content == null ? undefined : ts.createSourceFile(f,content,opts,true); },
    writeFile(){throw Error('no emit')}
  };
  const program = ts.createProgram([file],config,host);
  return ts.getPreEmitDiagnostics(program).filter(d=>d.category===ts.DiagnosticCategory.Error).map(d=>({code:'TS'+d.code,position:d.start}));
}
if (inspect('{ tray.clear(); }').length) throw Error("baseline failed");
const result = audit.models.map(m=>({model:m.model, staticOnly:true, version:ts.version,diagnostics:inspect(m.results[1].text)}));
console.log(JSON.stringify(result));
fs.writeFileSync(path.join(dir,"sensor.json"),JSON.stringify(result,null,2)+'\n');
