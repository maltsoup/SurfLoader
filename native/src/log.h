#pragma once

#include <stdarg.h>
#include <string>

namespace sl {

void log_init(const std::string& data_dir, int level, bool logcat);
void log_set_level(int level);
void log_set_logcat(bool enabled);
int log_parse_level(const char* value);

void log_write(int level, const char* tag, const char* fmt, ...) __attribute__((format(printf, 3, 4)));
void log_vwrite(int level, const char* tag, const char* fmt, va_list ap);

}  // namespace sl
