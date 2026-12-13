// SPDX-License-Identifier: Apache-2.0
// A one-shot evaluator for the isolated service only. No native host functions,
// file loaders, ReactHost, JSI modules, timers, inspector or promise queue.
#include <hermes/hermes.h>
#include <jni.h>
#include <memory>
#include <string>
#include <stdexcept>

// Do not invoke the transitive FBJNI initializer twice.
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_agentos_liveprobe_ProbeService_evaluate(JNIEnv* env, jclass, jbyteArray setup,
                                               jbyteArray body, jbyteArray check) {
    try {
        auto read = [&](jbyteArray part) -> std::string {
            jsize size = env->GetArrayLength(part);
            if (size <= 0 || size > 65536) throw std::invalid_argument("size");
            std::string text(size, ' ');
            env->GetByteArrayRegion(part, 0, size, reinterpret_cast<jbyte*>(text.data()));
            if (env->ExceptionCheck()) throw std::invalid_argument("input");
            return text;
        };
        if (!setup || bool(body) != bool(check)) return -1;
        const std::string fixture = read(setup);
        const std::string block = body ? read(body) : "";
        if (body && (block.front() != '{' || block.back() != '}')) return -1;
        const std::string condition = check ? "(\n" + read(check) + "\n)" : "";

        // Each call owns its runtime and all JSI values. The only inputs shared
        // between runs are immutable source strings. Never pump a task queue.
        auto trial = [&](const std::string& candidate, bool expected) -> bool {
            auto config = facebook::hermes::hardenedHermesRuntimeConfig();
            auto gc = config.getGCConfig().rebuild()
                          .withInitHeapSize(4u << 20)
                          .withMaxHeapSize(32u << 20)
                          .build();
            auto runtime = facebook::hermes::makeHermesRuntime(config.rebuild()
                                  .withGCConfig(gc)
                                  .withEnableEval(false)
                                  .withEnableJIT(false)
                                  .withMicrotaskQueue(false)
                                  .build());
            auto run = [&](const std::string& js) {
                // Parse source, never a bytecode header. Use separate programs so
                // the setup cannot comment out the call or the assertion.
                auto input = std::make_shared<facebook::jsi::StringBuffer>("\"use strict\";\n" + js);
                return runtime->evaluateJavaScript(input, "live-probe.js");
            };
            auto result = run(fixture);
            if (!candidate.empty()) {
                auto initial = run(condition);
                if (!initial.isBool() || initial.getBool()) return false;
                auto returned = run("(() => " + candidate + "\n)()");
                if (returned.isObject()) return false;  // includes promises
                result = run(condition);
            }
            return result.isBool() && result.getBool() == expected;
        };

        if (!trial(block, true)) return 0;
        // A stateful check can create its own false -> true transition. Require
        // the same check to remain strictly false around an empty callback too.
        if (body && !trial("{}", false)) return 0;
        return 1;
    } catch (...) {
        // Exception strings and JS values are private to this disposable process.
        return -1;
    }
}
