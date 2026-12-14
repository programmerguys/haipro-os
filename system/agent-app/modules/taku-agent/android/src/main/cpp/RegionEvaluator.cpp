// SPDX-License-Identifier: Apache-2.0
// One hermetic, synchronous call per disposable isolated process. This is not a
// ReactHost: no host functions, native modules, filesystem, timers or job pump.
#include <hermes/hermes.h>
#include <jni.h>
#include <memory>
#include <stdexcept>
#include <string>

namespace {
constexpr size_t kMaxBytes = 64 * 1024;

std::string read(JNIEnv* env, jbyteArray bytes) {
  if (!bytes) throw std::invalid_argument("missing");
  const jsize size = env->GetArrayLength(bytes);
  if (size <= 0 || static_cast<size_t>(size) > kMaxBytes) throw std::invalid_argument("size");
  std::string text(size, ' ');
  env->GetByteArrayRegion(bytes, 0, size, reinterpret_cast<jbyte*>(text.data()));
  if (env->ExceptionCheck()) throw std::invalid_argument("input");
  return text;
}
}  // namespace

// Do not re-run the transitive fbjni initializer for this library.
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
  return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_agentos_agent_bridge_regions_RegionProgramService_evaluateOnce(
    JNIEnv* env, jobject, jbyteArray source, jbyteArray input) {
  try {
    auto config = facebook::hermes::hardenedHermesRuntimeConfig();
    auto gc = config.getGCConfig().rebuild()
                  .withInitHeapSize(4u << 20)
                  .withMaxHeapSize(32u << 20)
                  .build();
    auto runtime = facebook::hermes::makeHermesRuntime(
        config.rebuild().withGCConfig(gc).withEnableEval(false)
            .withEnableJIT(false).withMicrotaskQueue(false).build());
    auto& rt = *runtime;
    auto json = rt.global().getPropertyAsObject(rt, "JSON");
    auto parse = json.getPropertyAsFunction(rt, "parse");
    auto stringify = json.getPropertyAsFunction(rt, "stringify");
    // Input is never parsed as executable text. Prefix before evaluating so
    // even arbitrary input bytes cannot be interpreted as a bytecode header.
    auto value = parse.call(rt, facebook::jsi::String::createFromUtf8(rt, read(env, input)));
    auto program = std::make_shared<facebook::jsi::StringBuffer>(
        "\"use strict\";\n(\n" + read(env, source) + "\n)");
    auto fn = runtime->evaluateJavaScript(program, "region.js").asObject(rt).asFunction(rt);
    auto output = stringify.call(rt, fn.call(rt, value));
    if (!output.isString()) return nullptr;
    const auto text = output.asString(rt).utf8(rt);
    if (text.empty() || text.size() > kMaxBytes) return nullptr;
    auto bytes = env->NewByteArray(static_cast<jsize>(text.size()));
    if (bytes) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(text.size()),
                                      reinterpret_cast<const jbyte*>(text.data()));
    return bytes;
  } catch (...) {
    // Never send user source, exception messages or stack traces across Binder.
    return nullptr;
  }
}
