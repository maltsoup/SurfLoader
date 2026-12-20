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

#include <string>
#include <vector>

#include "jvm.h"
#include "loader.h"
#include "log.h"
#include "ui.h"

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
    // Resolve the bootstrap UI class while we are still inside a native method
    // declared by the app class loader, and register activity callbacks before
    // the launcher activity is created.
    sl::ui::init(env);
    sl::ui::install(env, context);
    sl::start_loader(env, context);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_dev_surfloader_bootstrap_ModsOverlay_nativeListMods(JNIEnv* env, jclass /*clazz*/) {
    if (env == nullptr) return nullptr;

    jclass string_class = env->FindClass("java/lang/String");
    if (string_class == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }

    std::vector<sl::LoadedMod> mods = sl::snapshot_loaded_mods();
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(mods.size()), string_class, nullptr);
    env->DeleteLocalRef(string_class);
    if (result == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }

    auto sanitize = [](const std::string& value) {
        std::string out = value;
        for (char& c : out) {
            if (c == '\n' || c == '\r') c = ' ';
        }
        return out;
    };

    for (size_t i = 0; i < mods.size(); ++i) {
        const sl::LoadedMod& mod = mods[i];
        std::string entry = sanitize(mod.name) + "\n" + sanitize(mod.version) + "\n" +
                            sanitize(mod.author) + "\n" + (mod.initialized ? "1" : "0");
        jstring value = env->NewStringUTF(entry.c_str());
        if (value == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            continue;
        }
        env->SetObjectArrayElement(result, static_cast<jsize>(i), value);
        env->DeleteLocalRef(value);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    return result;
}
