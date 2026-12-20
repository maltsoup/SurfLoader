#include "log.h"

#include <android/log.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <atomic>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <mutex>

#include "surfloader/abi.h"

namespace sl {
namespace {

std::mutex g_log_mutex;
std::string g_log_path;
std::atomic<int> g_log_level{SL_LOG_INFO};
std::atomic<bool> g_logcat{true};
bool g_log_initialized = false;

int to_android_priority(int level) {
    switch (level) {
        case SL_LOG_DEBUG:
            return ANDROID_LOG_DEBUG;
        case SL_LOG_WARN:
            return ANDROID_LOG_WARN;
        case SL_LOG_ERROR:
            return ANDROID_LOG_ERROR;
        case SL_LOG_INFO:
        default:
            return ANDROID_LOG_INFO;
    }
}

}  // namespace

const char* log_level_name(int level) {
    switch (level) {
        case SL_LOG_DEBUG:
            return "DEBUG";
        case SL_LOG_INFO:
            return "INFO";
        case SL_LOG_WARN:
            return "WARN";
        case SL_LOG_ERROR:
            return "ERROR";
        default:
            return "?";
    }
}

int log_parse_level(const char* value) {
    if (value == nullptr) return SL_LOG_INFO;
    if (strcasecmp(value, "debug") == 0 || strcmp(value, "0") == 0) return SL_LOG_DEBUG;
    if (strcasecmp(value, "info") == 0 || strcmp(value, "1") == 0) return SL_LOG_INFO;
    if (strcasecmp(value, "warn") == 0 || strcasecmp(value, "warning") == 0 || strcmp(value, "2") == 0)
        return SL_LOG_WARN;
    if (strcasecmp(value, "error") == 0 || strcmp(value, "3") == 0) return SL_LOG_ERROR;
    return SL_LOG_INFO;
}

void log_set_level(int level) {
    if (level < SL_LOG_DEBUG) level = SL_LOG_DEBUG;
    if (level > SL_LOG_ERROR) level = SL_LOG_ERROR;
    g_log_level.store(level, std::memory_order_relaxed);
}

void log_set_logcat(bool enabled) {
    g_logcat.store(enabled, std::memory_order_relaxed);
}

void log_init(const std::string& data_dir, int level, bool logcat) {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_log_level.store(level, std::memory_order_relaxed);
    g_logcat.store(logcat, std::memory_order_relaxed);

    mkdir(data_dir.c_str(), 0700);
    std::string dir = data_dir + "/logs";
    mkdir(dir.c_str(), 0700);
    g_log_path = dir + "/loader.log";

    // Keep a single previous log around so repeated launches do not grow forever.
    struct stat st {};
    if (stat(g_log_path.c_str(), &st) == 0 && st.st_size > 2 * 1024 * 1024) {
        std::string old_path = g_log_path + ".1";
        remove(old_path.c_str());
        rename(g_log_path.c_str(), old_path.c_str());
    }
    g_log_initialized = true;
}

void log_vwrite(int level, const char* tag, const char* fmt, va_list ap) {
    if (level < g_log_level.load(std::memory_order_relaxed)) return;
    if (tag == nullptr) tag = "loader";
    if (fmt == nullptr) return;

    char message[2048];
    va_list copy;
    va_copy(copy, ap);
    vsnprintf(message, sizeof(message), fmt, copy);
    va_end(copy);

    if (g_logcat.load(std::memory_order_relaxed)) {
        __android_log_print(to_android_priority(level), "SurfLoader", "[%s] %s", tag, message);
    }

    std::lock_guard<std::mutex> lock(g_log_mutex);
    if (!g_log_initialized || g_log_path.empty()) return;
    FILE* fp = fopen(g_log_path.c_str(), "a");
    if (fp == nullptr) return;

    struct timespec ts {};
    clock_gettime(CLOCK_REALTIME, &ts);
    struct tm tm_now {};
    localtime_r(&ts.tv_sec, &tm_now);
    char time_buf[32];
    strftime(time_buf, sizeof(time_buf), "%Y-%m-%d %H:%M:%S", &tm_now);
    long tid = static_cast<long>(syscall(SYS_gettid));
    fprintf(fp, "%s.%03ld %ld %s/%s: %s\n", time_buf, ts.tv_nsec / 1000000L, tid,
            log_level_name(level), tag, message);
    fclose(fp);
}

void log_write(int level, const char* tag, const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    log_vwrite(level, tag, fmt, ap);
    va_end(ap);
}

}  // namespace sl
