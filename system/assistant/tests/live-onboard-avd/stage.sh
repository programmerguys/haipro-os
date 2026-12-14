#!/bin/bash
# Prepare the dedicated, already-provisioned test environment. Does not clear answers or change HOME.
set -euo pipefail
umask 077
module=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$module"/../../../.. && pwd)
qa="$root/out/live-onboard-qa"
work="$qa/first-boot"
test -d "$qa/snapshot/system/agent-app/src/liveonboard"
test -f "$qa/TakuAgent-qa.apk"
test -f "$qa/private/qa-hot.pem"
mkdir -p "$work"
cd "$work"
if [[ ! -d snapshot ]]; then cp -cR "$qa/snapshot" snapshot; fi
for script in push.sh start-worker build-runner; do install -m 700 "$module/$script" "./$script"; done
ln -sfn "$module/open.command" "./打开 LiveOS.command"
cat > './从头体验 LiveOS.command' <<'ZSH'
#!/bin/zsh
set -eu
cd "${0:A:h}"
exec ./打开\ LiveOS.command --new
ZSH
chmod 700 './从头体验 LiveOS.command'
src=snapshot/system/agent-app/src/liveonboard
for name in contract.ts OnboardSurface.tsx guided.ts GenerationHost.tsx; do
  cp "$root/system/agent-app/src/liveonboard/$name" "$src/$name"
done
if [[ ! -f hot/state.json ]]; then
  printf "%s\n" "import {guide} from './GenerationHost';" "export default guide(null, -1);" > "$src/Onboard.tsx"
fi
./build-runner
