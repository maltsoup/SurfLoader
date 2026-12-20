#pragma once

namespace sl {
namespace unity_ui {

// Hooks the game's main-menu lifecycle and adds a MODS button cloned from one
// of the game's own bottom-bar buttons. Must be called after libil2cpp.so is
// loaded; the function retries while IL2CPP metadata is still initializing.
void install();

}  // namespace unity_ui
}  // namespace sl
