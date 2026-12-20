#include "ui.h"

#include <android/log.h>

#include "jvm.h"
#include "log.h"
#include "surfloader/abi.h"

namespace sl {
namespace ui {
namespace {

jclass g_overlay_class = nullptr;
jmethodID g_install_method = nullptr;
jmethodID g_show_method = nullptr;

constexpr const char* kOverlayClass = "dev/surfloader/bootstrap/ModsOverlay";

void clear_exception(JNIEnv* env, const char* where) {
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        log_write(SL_LOG_WARN, "ui", "Java exception while %s", where);
    }
}

}  // namespace

void init(JNIEnv* env) {
    if (env == nullptr || g_overlay_class != nullptr) return;

    jclass local = env->FindClass(kOverlayClass);
    if (local == nullptr) {
        clear_exception(env, "looking up ModsOverlay");
        log_write(SL_LOG_WARN, "ui", "bootstrap UI class %s is unavailable; no in-game mod panel",
                  kOverlayClass);
        return;
    }

    g_overlay_class = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    if (g_overlay_class == nullptr) {
        log_write(SL_LOG_WARN, "ui", "could not keep a global reference to ModsOverlay");
        return;
    }

    g_install_method = env->GetStaticMethodID(
        g_overlay_class, "install", "(Landroid/content/Context;)V");
    if (g_install_method == nullptr) {
        clear_exception(env, "resolving ModsOverlay.install");
        log_write(SL_LOG_WARN, "ui", "ModsOverlay.install(Context) is unavailable");
    }

    g_show_method = env->GetStaticMethodID(g_overlay_class, "showPanel", "()V");
    if (g_show_method == nullptr) {
        clear_exception(env, "resolving ModsOverlay.showPanel");
        log_write(SL_LOG_WARN, "ui", "ModsOverlay.showPanel() is unavailable");
    }
}

void install(JNIEnv* env, jobject context) {
    if (env == nullptr || context == nullptr) return;
    if (g_overlay_class == nullptr || g_install_method == nullptr) return;

    env->CallStaticVoidMethod(g_overlay_class, g_install_method, context);
    clear_exception(env, "installing the in-game mods panel");
}

void show_panel() {
    if (g_overlay_class == nullptr || g_show_method == nullptr) return;

    JavaVM* vm = get_java_vm();
    if (vm == nullptr) return;

    JNIEnv* env = nullptr;
    bool attached = false;
    jint status = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    } else if (status != JNI_OK) {
        return;
    }
    if (env == nullptr) {
        if (attached) vm->DetachCurrentThread();
        return;
    }

    env->CallStaticVoidMethod(g_overlay_class, g_show_method);
    clear_exception(env, "showing the mods panel");

    if (attached) vm->DetachCurrentThread();
}

}  // namespace ui
}  // namespace sl
