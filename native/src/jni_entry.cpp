// JNI entry points for the bootstrap ContentProvider.
//
// The bootstrap DEX declares:
//   package dev.surfloader.bootstrap;
//   public final class BootstrapProvider extends ContentProvider {
//       private static native void start(Context context);
//   }
// The provider loads libsurfloader.so lazily inside try/catch so a missing
// or failed native library can never crash the game process.

#include <android/log.h>
#include <jni.h>

#include "jvm.h"
#include "loader.h"
#include "log.h"

namespace sl {
namespace {
JavaVM* g_vm = nullptr;
}

void set_java_vm(JavaVM* vm) {
    g_vm = vm;
}

JavaVM* get_java_vm() {
    return g_vm;
}

}  // namespace sl

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    sl::set_java_vm(vm);
    __android_log_print(ANDROID_LOG_INFO, "SurfLoader", "JNI_OnLoad: libsurfloader.so mapped");
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_surfloader_bootstrap_BootstrapProvider_start(JNIEnv* env, jclass /*clazz*/, jobject context) {
    if (env == nullptr || context == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, "SurfLoader", "start called with null context");
        return;
    }
    sl::start_loader(env, context);
}
