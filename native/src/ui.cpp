#include "ui.h"

#include <android/log.h>

#include "log.h"
#include "surfloader/abi.h"

namespace sl {
namespace ui {
namespace {

jclass g_overlay_class = nullptr;
jmethodID g_install_method = nullptr;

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
        log_write(SL_LOG_WARN, "ui", "bootstrap UI class %s is unavailable; no in-game button",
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
}

void install(JNIEnv* env, jobject context) {
    if (env == nullptr || context == nullptr) return;
    if (g_overlay_class == nullptr || g_install_method == nullptr) return;

    env->CallStaticVoidMethod(g_overlay_class, g_install_method, context);
    clear_exception(env, "installing the in-game mods button");
}

}  // namespace ui
}  // namespace sl
