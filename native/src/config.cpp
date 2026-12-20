#include "config.h"

#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <sstream>

#include "log.h"
#include "surfloader/abi.h"

namespace sl {
namespace {

std::string trim(const std::string& in) {
    size_t begin = 0;
    while (begin < in.size() && (in[begin] == ' ' || in[begin] == '\t' || in[begin] == '\r' || in[begin] == '\n'))
        ++begin;
    size_t end = in.size();
    while (end > begin && (in[end - 1] == ' ' || in[end - 1] == '\t' || in[end - 1] == '\r' || in[end - 1] == '\n'))
        --end;
    return in.substr(begin, end - begin);
}

int parse_bool(const std::string& value, int fallback) {
    if (value == "1" || value == "true" || value == "TRUE" || value == "yes" || value == "on") return 1;
    if (value == "0" || value == "false" || value == "FALSE" || value == "no" || value == "off") return 0;
    return fallback;
}

}  // namespace

void load_config_file(Config* config) {
    if (config == nullptr) return;
    const std::string path = config->data_dir + "/loader.conf";
    std::ifstream in(path);
    if (!in.is_open()) {
        log_write(SL_LOG_DEBUG, "config", "no loader.conf at %s, using defaults", path.c_str());
        return;
    }

    std::string line;
    while (std::getline(in, line)) {
        line = trim(line);
        if (line.empty() || line[0] == '#') continue;
        size_t eq = line.find('=');
        if (eq == std::string::npos) continue;
        std::string key = trim(line.substr(0, eq));
        std::string value = trim(line.substr(eq + 1));

        if (key == "wait_for") {
            config->wait_for.clear();
            std::stringstream ss(value);
            std::string item;
            while (std::getline(ss, item, ',')) {
                item = trim(item);
                if (!item.empty()) config->wait_for.push_back(item);
            }
        } else if (key == "wait_timeout_ms") {
            char* end = nullptr;
            errno = 0;
            long parsed = strtol(value.c_str(), &end, 10);
            if (errno == 0 && end != value.c_str() && parsed >= 0 && parsed <= 120000) {
                config->wait_timeout_ms = static_cast<int>(parsed);
            } else {
                log_write(SL_LOG_WARN, "config", "ignoring invalid wait_timeout_ms=%s", value.c_str());
            }
        } else if (key == "external_mods") {
            config->external_mods = parse_bool(value, config->external_mods ? 1 : 0) != 0;
        } else if (key == "logcat") {
            config->logcat = parse_bool(value, config->logcat ? 1 : 0) != 0;
        } else if (key == "log_level") {
            config->log_level = log_parse_level(value.c_str());
        } else {
            log_write(SL_LOG_DEBUG, "config", "ignoring unknown key '%s'", key.c_str());
        }
    }
}

}  // namespace sl
