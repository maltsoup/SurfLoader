#pragma once

#include "surfloader/abi.h"

namespace sl {

// Returns the process-wide host API table passed to mods.
const sl_api* host_api();

}  // namespace sl
