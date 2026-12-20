#include "loader.h"

#include <android/log.h>
#include <dlfcn.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <dirent.h>
#include <exception>
#include <mutex>
#include <thread>

#include "api.h"
#include "jvm.h"
#include "log.h"
#include "modules.h"
#include "ui.h"
#include "unity_ui.h"

namespace sl {
namespace {

std::atomic<bool> g_started{false};
std::mutex g_mods_mutex;
std::vector<LoadedMod> g_mods;

const char* kEmbeddedPrefix = "libslmod_";
const char* kNativeSuffix = ".so";

bool ends_with(const std::string& value, const std::string& suffix) {
    return value.size() >= suffix.size() &&
           value.compare(value.size() - suffix.size(), suffix.size(), suffix) == 0;
}

bool starts_with(const std::string& value, const std::string& prefix) {
    return value.size() >= prefix.size() && value.compare(0, prefix.size(), prefix) == 0;
}

void mkdir_p(const std::string& path) {
    if (path.empty()) return;
    std::string current;
    size_t start = 0;
    if (path[0] == '/') {
        current = "/";
        start = 1;
    }
    while (start <= path.size()) {
        size_t slash = path.find('/', start);
        std::string part = path.substr(start, slash == std::string::npos ? std::string::npos : slash - start);
        if (!part.empty()) {
            if (!current.empty() && current.back() != '/') current += '/';
            current += part;
            if (mkdir(current.c_str(), 0700) != 0 && errno != EEXIST) {
                // Best effort; caller logs if a subsequent operation fails.
            }
        }
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
}

std::vector<std::string> list_dir(const std::string& directory) {
    std::vector<std::string> names;
    DIR* dir = opendir(directory.c_str());
    if (dir == nullptr) return names;
    while (struct dirent* entry = readdir(dir)) {
        std::string name = entry->d_name;
        if (name == "." || name == "..") continue;
        names.push_back(std::move(name));
    }
    closedir(dir);
    std::sort(names.begin(), names.end());
    return names;
}

bool jstring_to_string(JNIEnv* env, jstring value, std::string* out) {
    if (value == nullptr) return false;
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return false;
    out->assign(chars);
    env->ReleaseStringUTFChars(value, chars);
    return true;
}

AppInfo query_app_info_impl(JNIEnv* env, jobject context) {
    AppInfo info;
    if (env == nullptr || context == nullptr) return info;

    jclass context_class = env->FindClass("android/content/Context");
    jclass app_info_class = env->FindClass("android/content/pm/ApplicationInfo");
    if (context_class == nullptr || app_info_class == nullptr) return info;

    jmethodID get_package_name = env->GetMethodID(context_class, "getPackageName", "()Ljava/lang/String;");
    jmethodID get_application_info =
        env->GetMethodID(context_class, "getApplicationInfo", "()Landroid/content/pm/ApplicationInfo;");
    jfieldID data_dir_field = env->GetFieldID(app_info_class, "dataDir", "Ljava/lang/String;");
    jfieldID native_lib_dir_field = env->GetFieldID(app_info_class, "nativeLibraryDir", "Ljava/lang/String;");

    if (get_package_name != nullptr) {
        jstring package_name = static_cast<jstring>(env->CallObjectMethod(context, get_package_name));
        jstring_to_string(env, package_name, &info.package_name);
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (package_name != nullptr) env->DeleteLocalRef(package_name);
    }

    if (get_application_info != nullptr) {
        jobject app_info = env->CallObjectMethod(context, get_application_info);
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (app_info != nullptr) {
            if (data_dir_field != nullptr) {
                jstring data_dir = static_cast<jstring>(env->GetObjectField(app_info, data_dir_field));
                jstring_to_string(env, data_dir, &info.data_dir);
                if (env->ExceptionCheck()) env->ExceptionClear();
                if (data_dir != nullptr) env->DeleteLocalRef(data_dir);
            }
            if (native_lib_dir_field != nullptr) {
                jstring native_dir = static_cast<jstring>(env->GetObjectField(app_info, native_lib_dir_field));
                jstring_to_string(env, native_dir, &info.native_library_dir);
                if (env->ExceptionCheck()) env->ExceptionClear();
                if (native_dir != nullptr) env->DeleteLocalRef(native_dir);
            }
            env->DeleteLocalRef(app_info);
        }
    }

    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(context_class);
    env->DeleteLocalRef(app_info_class);
    return info;
}

bool wait_for_game_modules(const Config& config) {
    if (config.wait_for.empty()) return true;

    const auto deadline =
        std::chrono::steady_clock::now() + std::chrono::milliseconds(config.wait_timeout_ms);
    std::vector<std::string> missing;
    bool reported_waiting = false;

    while (true) {
        missing.clear();
        for (const std::string& name : config.wait_for) {
            if (!find_module(name, nullptr)) missing.push_back(name);
        }
        if (missing.empty()) {
            log_write(SL_LOG_INFO, "loader", "all game libraries are loaded");
            return true;
        }
        if (std::chrono::steady_clock::now() >= deadline) break;
        if (!reported_waiting) {
            log_write(SL_LOG_INFO, "loader", "waiting up to %d ms for game libraries", config.wait_timeout_ms);
            reported_waiting = true;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }

    size_t present = config.wait_for.size() - missing.size();
    std::string missing_list;
    for (const std::string& name : missing) {
        if (!missing_list.empty()) missing_list += ", ";
        missing_list += name;
    }
    if (present == 0) {
        log_write(SL_LOG_ERROR, "loader", "timed out waiting for game libraries (%s); not loading mods",
                  missing_list.c_str());
        return false;
    }
    log_write(SL_LOG_WARN, "loader", "timed out waiting for %s; continuing with mods that can run",
              missing_list.c_str());
    return true;
}

void run_loader(JNIEnv* env, jobject context) {
    AppInfo info = query_app_info_impl(env, context);
    if (info.data_dir.empty()) {
        log_write(SL_LOG_ERROR, "loader", "could not query app data dir from Context; aborting");
        return;
    }

    const std::string loader_dir = info.data_dir + "/surfloader";
    mkdir_p(loader_dir);

    log_init(loader_dir, SL_LOG_INFO, true);

    Config config;
    config.data_dir = loader_dir;
    config.external_mods_dir = loader_dir + "/mods";
    load_config_file(&config);
    log_set_level(config.log_level);
    log_set_logcat(config.logcat);

    log_write(SL_LOG_INFO, "loader", "SurfLoader %s (ABI %u) starting", SL_VERSION, SL_ABI_VERSION);
    log_write(SL_LOG_INFO, "loader", "package=%s data=%s native=%s", info.package_name.c_str(),
              info.data_dir.c_str(), info.native_library_dir.c_str());

    if (!wait_for_game_modules(config)) {
        log_write(SL_LOG_ERROR, "loader", "aborting mod load: game libraries never appeared");
        return;
    }

    load_embedded_mods(info.native_library_dir);

    if (config.external_mods) {
        mkdir_p(config.external_mods_dir);
        load_external_mods(config.external_mods_dir);
    } else {
        log_write(SL_LOG_INFO, "loader", "external mods disabled by configuration");
    }

    size_t initialized = 0;
    size_t total = 0;
    {
        std::lock_guard<std::mutex> lock(g_mods_mutex);
        total = g_mods.size();
        for (const LoadedMod& mod : g_mods) {
            if (mod.initialized) ++initialized;
        }
    }
    log_write(SL_LOG_INFO, "loader", "startup complete: %zu/%zu mod(s) initialized", initialized, total);

    // Offer the in-game mods panel. The Java side registers activity
    // lifecycle callbacks and is idempotent. The visible MODS button is a
    // real game SimpleButton cloned by the IL2CPP bridge once the main menu
    // is shown, so it only exists on the home screen.
    ui::install(env, context);
    unity_ui::install();
}

}  // namespace

AppInfo query_app_info(JNIEnv* env, jobject context) {
    return query_app_info_impl(env, context);
}

bool load_mod_file(const std::string& path, bool embedded) {
    const char* kind = embedded ? "embedded" : "external";
    try {
        dlerror();
        void* handle = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (handle == nullptr) {
            const char* error = dlerror();
            log_write(SL_LOG_ERROR, "loader", "dlopen(%s mod %s) failed: %s", kind, path.c_str(),
                      error != nullptr ? error : "unknown error");
            return false;
        }

        dlerror();
        void* symbol = dlsym(handle, SL_MOD_ENTRY_SYMBOL);
        const char* symbol_error = dlerror();
        if (symbol == nullptr || symbol_error != nullptr) {
            log_write(SL_LOG_ERROR, "loader", "%s mod %s has no %s symbol", kind, path.c_str(),
                      SL_MOD_ENTRY_SYMBOL);
            dlclose(handle);
            return false;
        }

        auto entry = reinterpret_cast<sl_mod_entry_fn>(symbol);
        const sl_mod_descriptor* descriptor = nullptr;
        try {
            descriptor = entry(SL_ABI_VERSION);
        } catch (...) {
            log_write(SL_LOG_ERROR, "loader", "%s mod %s threw from sl_mod_entry", kind, path.c_str());
            dlclose(handle);
            return false;
        }
        if (descriptor == nullptr) {
            log_write(SL_LOG_ERROR, "loader", "%s mod %s returned a null descriptor", kind, path.c_str());
            dlclose(handle);
            return false;
        }
        if (descriptor->struct_size < sizeof(sl_mod_descriptor)) {
            log_write(SL_LOG_ERROR, "loader", "%s mod %s has too small descriptor (struct_size=%u)",
                      kind, path.c_str(), descriptor->struct_size);
            dlclose(handle);
            return false;
        }
        if (descriptor->abi_version != SL_ABI_VERSION) {
            log_write(SL_LOG_ERROR, "loader", "%s mod %s targets ABI %u, host is %u", kind, path.c_str(),
                      descriptor->abi_version, SL_ABI_VERSION);
            dlclose(handle);
            return false;
        }
        if (descriptor->id == nullptr || descriptor->id[0] == '\0' || descriptor->name == nullptr ||
            descriptor->init == nullptr) {
            log_write(SL_LOG_ERROR, "loader", "%s mod %s has an incomplete descriptor", kind, path.c_str());
            dlclose(handle);
            return false;
        }

        LoadedMod mod;
        mod.id = descriptor->id;
        mod.name = descriptor->name;
        mod.version = descriptor->version != nullptr ? descriptor->version : "?";
        mod.author = descriptor->author != nullptr ? descriptor->author : "?";
        mod.path = path;
        mod.handle = handle;
        mod.descriptor = descriptor;

        {
            std::lock_guard<std::mutex> lock(g_mods_mutex);
            for (const LoadedMod& existing : g_mods) {
                if (existing.id == mod.id) {
                    log_write(SL_LOG_WARN, "loader",
                              "skipping %s mod %s: duplicate id '%s' (already loaded from %s)",
                              kind, path.c_str(), mod.id.c_str(), existing.path.c_str());
                    dlclose(handle);
                    return false;
                }
            }
            g_mods.push_back(mod);
        }

        log_write(SL_LOG_INFO, "loader", "loaded %s mod %s (%s v%s by %s) from %s", kind, mod.id.c_str(),
                  mod.name.c_str(), mod.version.c_str(), mod.author.c_str(), path.c_str());

        log_write(SL_LOG_INFO, "loader", "initializing mod %s", mod.id.c_str());
        int rc = -1;
        try {
            rc = descriptor->init(host_api());
        } catch (...) {
            log_write(SL_LOG_ERROR, "loader", "mod %s threw from init", mod.id.c_str());
        }
        if (rc != 0) {
            log_write(SL_LOG_ERROR, "loader", "mod %s init failed with %d; keeping it mapped so hook "
                      "trampolines stay valid", mod.id.c_str(), rc);
        } else {
            log_write(SL_LOG_INFO, "loader", "mod %s initialized", mod.id.c_str());
        }

        {
            std::lock_guard<std::mutex> lock(g_mods_mutex);
            for (LoadedMod& stored : g_mods) {
                if (stored.handle == handle) {
                    stored.initialized = rc == 0;
                    break;
                }
            }
        }
        return true;
    } catch (const std::exception& e) {
        log_write(SL_LOG_ERROR, "loader", "%s mod %s failed with exception: %s", kind, path.c_str(), e.what());
    } catch (...) {
        log_write(SL_LOG_ERROR, "loader", "%s mod %s failed with an unknown exception", kind, path.c_str());
    }
    return false;
}

void load_embedded_mods(const std::string& native_library_dir) {
    if (native_library_dir.empty()) {
        log_write(SL_LOG_WARN, "loader", "native library dir is empty; skipping embedded mods");
        return;
    }
    size_t found = 0;
    for (const std::string& name : list_dir(native_library_dir)) {
        if (!starts_with(name, kEmbeddedPrefix) || !ends_with(name, kNativeSuffix)) continue;
        ++found;
        load_mod_file(native_library_dir + "/" + name, true);
    }
    if (found == 0) {
        log_write(SL_LOG_INFO, "loader", "no embedded mods (%s*.so) found in %s", kEmbeddedPrefix,
                  native_library_dir.c_str());
    }
}

void load_external_mods(const std::string& directory) {
    size_t found = 0;
    for (const std::string& name : list_dir(directory)) {
        if (!ends_with(name, kNativeSuffix)) continue;
        ++found;
        load_mod_file(directory + "/" + name, false);
    }
    if (found == 0) {
        log_write(SL_LOG_DEBUG, "loader", "no external mods found in %s", directory.c_str());
    }
}

const std::vector<LoadedMod>& loaded_mods() {
    return g_mods;
}

std::vector<LoadedMod> snapshot_loaded_mods() {
    std::lock_guard<std::mutex> lock(g_mods_mutex);
    return g_mods;
}

void start_loader(JNIEnv* env, jobject context) {
    bool expected = false;
    if (!g_started.compare_exchange_strong(expected, true)) {
        log_write(SL_LOG_WARN, "loader", "start_loader called more than once; ignoring");
        return;
    }

    try {
        // Local refs cannot be used from a new thread, so promote the context.
        jobject global_context = env->NewGlobalRef(context);
        if (global_context == nullptr) {
            log_write(SL_LOG_ERROR, "loader", "could not promote Context to a global reference");
            return;
        }

        std::thread([global_context]() {
            JavaVM* vm = get_java_vm();
            JNIEnv* thread_env = nullptr;
            bool attached = false;
            if (vm != nullptr) {
                jint rc = vm->GetEnv(reinterpret_cast<void**>(&thread_env), JNI_VERSION_1_6);
                if (rc == JNI_EDETACHED) {
                    if (vm->AttachCurrentThread(&thread_env, nullptr) == JNI_OK) attached = true;
                }
            }
            if (thread_env != nullptr) {
                try {
                    run_loader(thread_env, global_context);
                } catch (const std::exception& e) {
                    log_write(SL_LOG_ERROR, "loader", "loader thread failed: %s", e.what());
                } catch (...) {
                    log_write(SL_LOG_ERROR, "loader", "loader thread failed with an unknown exception");
                }
                thread_env->DeleteGlobalRef(global_context);
            } else {
                __android_log_print(ANDROID_LOG_ERROR, "SurfLoader",
                                    "could not attach loader thread to the JVM");
            }
            if (attached && vm != nullptr) vm->DetachCurrentThread();
        }).detach();
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, "SurfLoader", "could not start loader thread: %s", e.what());
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, "SurfLoader", "could not start loader thread");
    }
}

}  // namespace sl
