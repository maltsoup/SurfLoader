#pragma once

#include <jni.h>

namespace sl {

void set_java_vm(JavaVM* vm);
JavaVM* get_java_vm();

}  // namespace sl
