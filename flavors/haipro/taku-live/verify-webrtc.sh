#!/usr/bin/env bash
# WebRTC resolves JniZero.init() by name at JNI_OnLoad. Check the packaged
# method, not the unminified AAR, a class-name string, or the keep rule.
set -euo pipefail
export LC_ALL=C
"${1:?Android build-tools directory required}/dexdump" "${2:?release APK required}" |
  awk '
    /Class descriptor/ { inside = ($0 ~ /Lorg\/jni_zero\/JniZero;/); method = 0; typed = 0 }
    inside && $1 == "name" { method = ($3 == "\047init\047"); typed = 0 }
    inside && method && $1 == "type" { typed = ($3 == "\047()[Ljava/lang/Object;\047") }
    inside && method && typed && $1 == "access" && /STATIC/ { found = 1 }
    END {
      if (!found) {
        print "Missing WebRTC JNI bootstrap org.jni_zero.JniZero.init() in release DEX" > "/dev/stderr"
        exit 1
      }
    }'
