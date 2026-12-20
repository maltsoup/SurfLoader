#pragma once

#include <string>
#include <vector>

namespace sl {

struct Config {
    std::string data_dir;
    std::string embedded_mods_dir;
    std::string external_mods_dir;

    // Game libraries that should be mapped before mods are initialized.
    std::vector<std::string> wait_for = {"libunity.so", "libil2cpp.so"};
    int wait_timeout_ms = 20000;
    bool external_mods = true;
    bool logcat = true;
    int log_level = 1;  // INFO
};

// Applies key=value overrides from <data_dir>/loader.conf.
void load_config_file(Config* config);

}  // namespace sl
