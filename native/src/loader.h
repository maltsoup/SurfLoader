#pragma once

#include <jni.h>

#include <string>
#include <vector>

#include "config.h"
#include "surfloader/abi.h"

namespace sl {

struct AppInfo {
    std::string package_name;
    std::string data_dir;
    std::string native_library_dir;
};

struct LoadedMod {
    std::string id;
    std::string name;
    std::string version;
    std::string author;
    std::string path;
    void* handle = nullptr;
    const sl_mod_descriptor* descriptor = nullptr;
    bool initialized = false;
};

// One-time loader entry. Safe to call from any thread; later calls are ignored.
void start_loader(JNIEnv* env, jobject context);

// Queries package/data/native-lib paths from the Android Context object.
AppInfo query_app_info(JNIEnv* env, jobject context);

// Loads one mod shared object. Returns true when the mod was accepted.
bool load_mod_file(const std::string& path, bool embedded);

// Loads every `libslmod_*.so` in the native library directory.
void load_embedded_mods(const std::string& native_library_dir);

// Loads every `*.so` in the external mods directory (non-recursive).
void load_external_mods(const std::string& directory);

const std::vector<LoadedMod>& loaded_mods();

// Returns a thread-safe copy of the loaded mod list (used by the in-game UI).
std::vector<LoadedMod> snapshot_loaded_mods();

}  // namespace sl
