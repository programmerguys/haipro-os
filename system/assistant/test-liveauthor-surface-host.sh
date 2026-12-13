#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
jdk="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
if [[ ! -x "$jdk/bin/javac" ]]; then
    jdk="$(python3 -c 'import os,shutil;print(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("javac")))))')"
fi
mkdir -p out/liveauthor-surface-host
classes="$(mktemp -d "$PWD/out/liveauthor-surface-host/run.XXXXXXXX")"
"$jdk/bin/javac" --release 17 -Xlint:all -Werror -encoding UTF-8 -d "$classes" \
    system/assistant/broker/org/agentos/lab/LiveAuthorSurface.java \
    system/assistant/tests/liveauthor-surface/org/agentos/lab/LiveAuthorSurfaceTest.java
"$jdk/bin/java" -cp "$classes" org.agentos.lab.LiveAuthorSurfaceTest "$@"
