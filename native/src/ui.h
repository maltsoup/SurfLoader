#pragma once

#include <jni.h>

namespace sl {
namespace ui {

// Caches the bootstrap UI class/method on the JNI thread that loaded the
// library. Must be called from a native method declared by a bootstrap class
// so FindClass() uses the app class loader.
void init(JNIEnv* env);

// Registers the in-game mods overlay. Safe to call from any thread; the Java
// side marshals to the main looper and is idempotent.
void install(JNIEnv* env, jobject context);

}  // namespace ui
}  // namespace sl
