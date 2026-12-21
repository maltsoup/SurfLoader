#include "unity_ui.h"

#include <unistd.h>

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>

#include "log.h"
#include "memory.h"
#include "modules.h"
#include "surfloader/abi.h"
#include "ui.h"

namespace sl {
namespace unity_ui {
namespace {

// Minimal IL2CPP ABI declarations. The full generated header is enormous and
// changes with every game build, so only the stable public API and the two
// structures we read directly are declared here.
struct Il2CppObject {
    void* klass;
    void* monitor;
};

struct Il2CppString {
    Il2CppObject object;
    int32_t length;
    uint16_t chars[1];
};

struct Il2CppArray {
    Il2CppObject object;
    void* bounds;
    size_t max_length;
    Il2CppObject* items[1];
};

struct MethodInfo {
    void* method_pointer;
    void* virtual_method_pointer;
};

struct Vector2 {
    float x;
    float y;
};

struct Vector3 {
    float x;
    float y;
    float z;
};

struct Api {
    void* (*domain_get)();
    const void** (*domain_get_assemblies)(const void*, size_t*);
    const void* (*assembly_get_image)(const void*);
    const char* (*image_get_name)(const void*);
    void* (*class_from_name)(const void*, const char*, const char*);
    const void* (*class_get_method_from_name)(void*, const char*, int);
    Il2CppObject* (*runtime_invoke)(const void*, void*, void**, Il2CppObject**);
    Il2CppString* (*string_new)(const char*);
    void* (*class_get_field_from_name)(void*, const char*);
    void (*field_set_value)(void*, void*, void*);
    size_t (*array_length)(Il2CppArray*);
    const void* (*class_get_type)(void*);
    Il2CppObject* (*type_get_object)(const void*);
    const void* (*class_get_methods)(void*, void**);
    const char* (*method_get_name)(const void*);
    uint32_t (*method_get_param_count)(const void*);
    const void* (*method_get_param)(const void*, uint32_t);
    bool (*method_is_generic)(const void*);
    int (*type_get_type)(const void*);
    uint32_t (*gchandle_new)(Il2CppObject*, bool);
    Il2CppObject* (*gchandle_get_target)(uint32_t);
    void (*gchandle_free)(uint32_t);
    void* (*object_get_class)(Il2CppObject*);
    bool (*class_is_assignable_from)(void*, void*);
    void (*format_exception)(const void*, char*, int);
};

Api g_api;
bool g_api_loaded = false;
bool g_hooked = false;

const void* g_game_image = nullptr;

void* g_object_class = nullptr;
void* g_game_object_class = nullptr;
void* g_component_class = nullptr;
void* g_transform_class = nullptr;
void* g_rect_transform_class = nullptr;
void* g_simple_button_class = nullptr;
void* g_main_menu_slice_class = nullptr;

const void* g_component_get_transform = nullptr;
const void* g_component_get_game_object = nullptr;
const void* g_transform_get_parent = nullptr;
const void* g_transform_set_parent = nullptr;
const void* g_transform_set_as_last_sibling = nullptr;
const void* g_transform_set_local_scale = nullptr;
const void* g_object_get_name = nullptr;
const void* g_object_set_name = nullptr;
const void* g_game_object_set_active = nullptr;
const void* g_object_is_alive = nullptr;
const void* g_find_objects_of_type = nullptr;
const void* g_instantiate = nullptr;
const void* g_simple_button_set_label = nullptr;
const void* g_rect_set_anchor_min = nullptr;
const void* g_rect_set_anchor_max = nullptr;
const void* g_rect_set_pivot = nullptr;
const void* g_rect_set_size_delta = nullptr;
const void* g_rect_set_anchored_position = nullptr;
const void* g_rect_get_size_delta = nullptr;

// IL2CPP generated methods take `(this, const MethodInfo*)` on arm64 (the
// MethodInfo pointer is passed even for non-generic methods). Every wrapper
// forwards both registers so the original code always runs exactly as the game
// called it.
using HookedMethodFn = void (*)(void* self, const void* method_info);

HookedMethodFn g_original_clicked = nullptr;

// The cloned button is pinned with a GC handle: it is referenced from native
// globals only, which a moving or precise GC is not required to scan.
uint32_t g_mods_handle = 0;
bool g_mods_handle_valid = false;
bool g_missing_source_logged = false;
bool g_creating = false;

constexpr size_t kMaxHooks = 16;
constexpr size_t kMaxSliceHooks = 8;
void* g_hooked_targets[kMaxHooks] = {};
void* g_hooked_originals[kMaxHooks] = {};
size_t g_hooked_count = 0;

// Every hooked slice class needs its own original trampoline. Sharing one
// pointer across the whole MainMenuSlice family would call the wrong class's
// implementation with the wrong `this` object and crash the game.
HookedMethodFn g_view_originals[kMaxSliceHooks] = {};
HookedMethodFn g_destroy_originals[kMaxSliceHooks] = {};
size_t g_view_hook_count = 0;
size_t g_destroy_hook_count = 0;

std::string read_string(Il2CppObject* object) {
    if (object == nullptr) return {};
    auto* value = reinterpret_cast<Il2CppString*>(object);
    if (value->length <= 0) return {};
    const int32_t length = value->length;
    std::string out;
    out.reserve(static_cast<size_t>(length));
    for (int32_t i = 0; i < length; ++i) {
        uint32_t c = value->chars[i];
        if (c < 0x80) {
            out.push_back(static_cast<char>(c));
        } else if (c < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (c >> 6)));
            out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xE0 | (c >> 12)));
            out.push_back(static_cast<char>(0x80 | ((c >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
        }
    }
    return out;
}

bool load_api() {
    if (g_api_loaded) return true;

    Module module;
    if (!find_module("libil2cpp.so", &module)) return false;

    auto symbol = [&module](const char* name) { return resolve_symbol(module, name); };

    g_api.domain_get = reinterpret_cast<decltype(g_api.domain_get)>(symbol("il2cpp_domain_get"));
    g_api.domain_get_assemblies = reinterpret_cast<decltype(g_api.domain_get_assemblies)>(
        symbol("il2cpp_domain_get_assemblies"));
    g_api.assembly_get_image = reinterpret_cast<decltype(g_api.assembly_get_image)>(
        symbol("il2cpp_assembly_get_image"));
    g_api.image_get_name = reinterpret_cast<decltype(g_api.image_get_name)>(symbol("il2cpp_image_get_name"));
    g_api.class_from_name = reinterpret_cast<decltype(g_api.class_from_name)>(symbol("il2cpp_class_from_name"));
    g_api.class_get_method_from_name = reinterpret_cast<decltype(g_api.class_get_method_from_name)>(
        symbol("il2cpp_class_get_method_from_name"));
    g_api.runtime_invoke = reinterpret_cast<decltype(g_api.runtime_invoke)>(symbol("il2cpp_runtime_invoke"));
    g_api.string_new = reinterpret_cast<decltype(g_api.string_new)>(symbol("il2cpp_string_new"));
    g_api.class_get_field_from_name = reinterpret_cast<decltype(g_api.class_get_field_from_name)>(
        symbol("il2cpp_class_get_field_from_name"));
    g_api.field_set_value = reinterpret_cast<decltype(g_api.field_set_value)>(symbol("il2cpp_field_set_value"));
    g_api.array_length = reinterpret_cast<decltype(g_api.array_length)>(symbol("il2cpp_array_length"));
    g_api.class_get_type = reinterpret_cast<decltype(g_api.class_get_type)>(symbol("il2cpp_class_get_type"));
    g_api.type_get_object = reinterpret_cast<decltype(g_api.type_get_object)>(symbol("il2cpp_type_get_object"));
    g_api.class_get_methods = reinterpret_cast<decltype(g_api.class_get_methods)>(
        symbol("il2cpp_class_get_methods"));
    g_api.method_get_name = reinterpret_cast<decltype(g_api.method_get_name)>(symbol("il2cpp_method_get_name"));
    g_api.method_get_param_count = reinterpret_cast<decltype(g_api.method_get_param_count)>(
        symbol("il2cpp_method_get_param_count"));
    g_api.method_get_param = reinterpret_cast<decltype(g_api.method_get_param)>(
        symbol("il2cpp_method_get_param"));
    g_api.method_is_generic = reinterpret_cast<decltype(g_api.method_is_generic)>(
        symbol("il2cpp_method_is_generic"));
    g_api.type_get_type = reinterpret_cast<decltype(g_api.type_get_type)>(symbol("il2cpp_type_get_type"));
    g_api.gchandle_new = reinterpret_cast<decltype(g_api.gchandle_new)>(symbol("il2cpp_gchandle_new"));
    g_api.gchandle_get_target = reinterpret_cast<decltype(g_api.gchandle_get_target)>(
        symbol("il2cpp_gchandle_get_target"));
    g_api.gchandle_free = reinterpret_cast<decltype(g_api.gchandle_free)>(symbol("il2cpp_gchandle_free"));
    g_api.object_get_class = reinterpret_cast<decltype(g_api.object_get_class)>(symbol("il2cpp_object_get_class"));
    g_api.class_is_assignable_from = reinterpret_cast<decltype(g_api.class_is_assignable_from)>(
        symbol("il2cpp_class_is_assignable_from"));
    g_api.format_exception = reinterpret_cast<decltype(g_api.format_exception)>(
        symbol("il2cpp_format_exception"));

    const bool complete = g_api.domain_get != nullptr && g_api.domain_get_assemblies != nullptr &&
                          g_api.assembly_get_image != nullptr && g_api.image_get_name != nullptr &&
                          g_api.class_from_name != nullptr && g_api.class_get_method_from_name != nullptr &&
                          g_api.runtime_invoke != nullptr && g_api.string_new != nullptr &&
                          g_api.class_get_field_from_name != nullptr && g_api.field_set_value != nullptr &&
                          g_api.class_get_type != nullptr && g_api.type_get_object != nullptr &&
                          g_api.class_get_methods != nullptr && g_api.method_get_name != nullptr &&
                          g_api.method_get_param_count != nullptr && g_api.method_get_param != nullptr &&
                          g_api.method_is_generic != nullptr && g_api.type_get_type != nullptr &&
                          g_api.gchandle_new != nullptr && g_api.gchandle_get_target != nullptr &&
                          g_api.gchandle_free != nullptr && g_api.object_get_class != nullptr &&
                          g_api.class_is_assignable_from != nullptr;
    if (!complete) {
        log_write(SL_LOG_ERROR, "unity_ui", "libil2cpp.so is missing required il2cpp_* exports");
        return false;
    }
    g_api_loaded = true;
    return true;
}

const void* find_image(const char* wanted) {
    void* domain = g_api.domain_get();
    if (domain == nullptr) return nullptr;

    size_t count = 0;
    const void** assemblies = g_api.domain_get_assemblies(domain, &count);
    if (assemblies == nullptr) return nullptr;

    const std::string target = wanted;
    const std::string target_without_extension =
        target.size() > 4 && target.compare(target.size() - 4, 4, ".dll") == 0
            ? target.substr(0, target.size() - 4)
            : target;

    for (size_t i = 0; i < count; ++i) {
        if (assemblies[i] == nullptr) continue;
        const void* image = g_api.assembly_get_image(assemblies[i]);
        if (image == nullptr) continue;
        const char* name = g_api.image_get_name(image);
        if (name == nullptr) continue;
        const std::string value = name;
        if (value == target || value == target_without_extension) return image;
    }
    return nullptr;
}

void* find_class(const void* image, const char* namespaze, const char* name) {
    if (image == nullptr) return nullptr;
    return g_api.class_from_name(image, namespaze, name);
}

const void* method(void* klass, const char* name, int argc) {
    if (klass == nullptr) return nullptr;
    return g_api.class_get_method_from_name(klass, name, argc);
}

constexpr int kIl2CppTypeString = 0x0e;

// Pick the first non-generic overload with the requested argument count and
// (optionally) parameter type. Needed where the game has overloaded methods
// such as SimpleButton.SetLabel(string / Func<string>) or generic
// UnityEngine.Object.Instantiate<T>(T) next to Instantiate(Object).
const void* find_overload(void* klass, const char* name, int argc, int first_param_type) {
    if (klass == nullptr) return nullptr;
    void* iter = nullptr;
    const void* match = nullptr;
    while (const void* candidate = g_api.class_get_methods(klass, &iter)) {
        const char* candidate_name = g_api.method_get_name(candidate);
        if (candidate_name == nullptr || std::strcmp(candidate_name, name) != 0) continue;
        if (g_api.method_get_param_count(candidate) != static_cast<uint32_t>(argc)) continue;
        if (g_api.method_is_generic(candidate)) continue;
        if (first_param_type >= 0) {
            if (argc < 1) continue;
            const void* parameter = g_api.method_get_param(candidate, 0);
            if (parameter == nullptr || g_api.type_get_type(parameter) != first_param_type) continue;
        }
        if (match == nullptr) match = candidate;
    }
    return match;
}

bool resolve_classes() {
    const void* core = find_image("UnityEngine.CoreModule.dll");
    const void* game = find_image("Assembly-CSharp.dll");
    if (core == nullptr || game == nullptr) return false;
    g_game_image = game;

    g_object_class = find_class(core, "UnityEngine", "Object");
    g_game_object_class = find_class(core, "UnityEngine", "GameObject");
    g_component_class = find_class(core, "UnityEngine", "Component");
    g_transform_class = find_class(core, "UnityEngine", "Transform");
    g_rect_transform_class = find_class(core, "UnityEngine", "RectTransform");
    g_simple_button_class = find_class(game, "SYBO.Components.UI", "SimpleButton");
    g_main_menu_slice_class = find_class(game, "SYBO.Subway", "MainMenuSlice");

    if (g_object_class == nullptr || g_game_object_class == nullptr || g_component_class == nullptr ||
        g_transform_class == nullptr || g_rect_transform_class == nullptr ||
        g_simple_button_class == nullptr || g_main_menu_slice_class == nullptr) {
        return false;
    }

    g_component_get_transform = method(g_component_class, "get_transform", 0);
    g_component_get_game_object = method(g_component_class, "get_gameObject", 0);
    g_transform_get_parent = method(g_transform_class, "get_parent", 0);
    g_transform_set_parent = method(g_transform_class, "SetParent", 2);
    g_transform_set_as_last_sibling = method(g_transform_class, "SetAsLastSibling", 0);
    g_transform_set_local_scale = method(g_transform_class, "set_localScale", 1);
    g_object_get_name = method(g_object_class, "get_name", 0);
    g_object_set_name = method(g_object_class, "set_name", 1);
    g_game_object_set_active = method(g_game_object_class, "SetActive", 1);
    g_object_is_alive = method(g_object_class, "IsNativeObjectAlive", 1);
    g_find_objects_of_type = method(g_object_class, "FindObjectsOfType", 2);
    g_instantiate = find_overload(g_object_class, "Instantiate", 1, -1);
    g_simple_button_set_label = find_overload(g_simple_button_class, "SetLabel", 1, kIl2CppTypeString);
    g_rect_set_anchor_min = method(g_rect_transform_class, "set_anchorMin", 1);
    g_rect_set_anchor_max = method(g_rect_transform_class, "set_anchorMax", 1);
    g_rect_set_pivot = method(g_rect_transform_class, "set_pivot", 1);
    g_rect_set_size_delta = method(g_rect_transform_class, "set_sizeDelta", 1);
    g_rect_set_anchored_position = method(g_rect_transform_class, "set_anchoredPosition", 1);
    g_rect_get_size_delta = method(g_rect_transform_class, "get_sizeDelta", 0);

    const bool complete = g_component_get_transform != nullptr && g_component_get_game_object != nullptr &&
                          g_transform_get_parent != nullptr && g_transform_set_parent != nullptr &&
                          g_transform_set_as_last_sibling != nullptr &&
                          g_transform_set_local_scale != nullptr && g_object_get_name != nullptr &&
                          g_object_set_name != nullptr && g_game_object_set_active != nullptr &&
                          g_find_objects_of_type != nullptr &&
                          g_instantiate != nullptr && g_simple_button_set_label != nullptr &&
                          g_rect_set_anchor_min != nullptr && g_rect_set_anchor_max != nullptr &&
                          g_rect_set_pivot != nullptr && g_rect_set_size_delta != nullptr &&
                          g_rect_set_anchored_position != nullptr && g_rect_get_size_delta != nullptr;
    if (!complete) {
        log_write(SL_LOG_ERROR, "unity_ui", "could not resolve one or more Unity/SYBO UI methods");
        return false;
    }
    return true;
}

void log_managed_exception(const char* what, Il2CppObject* exception) {
    char buffer[400];
    buffer[0] = '\0';
    if (exception != nullptr && g_api.format_exception != nullptr) {
        g_api.format_exception(exception, buffer, static_cast<int>(sizeof(buffer)));
    }
    for (char* p = buffer; *p != '\0'; ++p) {
        if (*p == '\n' || *p == '\r') *p = ' ';
    }
    if (buffer[0] != '\0') {
        log_write(SL_LOG_WARN, "unity_ui", "IL2CPP exception while %s: %.300s", what, buffer);
    } else {
        log_write(SL_LOG_WARN, "unity_ui", "IL2CPP exception while %s", what);
    }
}

bool invoke(const void* method_info, void* object, void** params, Il2CppObject** result,
            const char* what) {
    if (method_info == nullptr) return false;
    Il2CppObject* exception = nullptr;
    Il2CppObject* value = g_api.runtime_invoke(method_info, object, params, &exception);
    if (exception != nullptr) {
        log_managed_exception(what, exception);
        if (result != nullptr) *result = nullptr;
        return false;
    }
    if (result != nullptr) *result = value;
    return true;
}

Il2CppObject* invoke_object(const void* method_info, void* object, void** params, const char* what) {
    Il2CppObject* result = nullptr;
    if (!invoke(method_info, object, params, &result, what)) return nullptr;
    return result;
}

Il2CppObject* component_transform(Il2CppObject* component) {
    return invoke_object(g_component_get_transform, component, nullptr, "Component.get_transform");
}

Il2CppObject* component_game_object(Il2CppObject* component) {
    return invoke_object(g_component_get_game_object, component, nullptr, "Component.get_gameObject");
}

std::string object_name(Il2CppObject* object) {
    if (object == nullptr) return {};
    return read_string(invoke_object(g_object_get_name, object, nullptr, "Object.get_name"));
}

bool set_rect_vector(const void* method_info, Il2CppObject* rect_transform, float x, float y,
                     const char* what) {
    if (method_info == nullptr) return false;
    Vector2 value{x, y};
    void* params[1] = {&value};
    return invoke(method_info, rect_transform, params, nullptr, what);
}

bool read_boxed_vector2(Il2CppObject* boxed, Vector2* out) {
    if (boxed == nullptr || out == nullptr) return false;
    std::memcpy(out, reinterpret_cast<const char*>(boxed) + sizeof(Il2CppObject), sizeof(Vector2));
    return true;
}

bool is_rect_transform(Il2CppObject* object) {
    if (object == nullptr || g_rect_transform_class == nullptr) return false;
    void* klass = g_api.object_get_class != nullptr ? g_api.object_get_class(object) : nullptr;
    if (klass == nullptr) return false;
    if (g_api.class_is_assignable_from == nullptr) return true;
    return g_api.class_is_assignable_from(g_rect_transform_class, klass);
}

Il2CppObject* find_ancestor_transform(Il2CppObject* start, const char* needle, int max_depth) {
    Il2CppObject* current = start;
    for (int depth = 0; depth < max_depth && current != nullptr; ++depth) {
        Il2CppObject* current_object = component_game_object(current);
        const std::string name = object_name(current_object);
        if (name.find(needle) != std::string::npos) return current;
        current = invoke_object(g_transform_get_parent, current, nullptr, "Transform.get_parent");
    }
    return nullptr;
}

Il2CppObject* find_source_button() {
    if (g_api.class_get_type == nullptr || g_api.type_get_object == nullptr) return nullptr;

    const void* type = g_api.class_get_type(g_simple_button_class);
    Il2CppObject* type_object = type != nullptr ? g_api.type_get_object(type) : nullptr;
    if (type_object == nullptr) return nullptr;

    Il2CppObject* fallback = nullptr;
    for (int pass = 0; pass < 2 && fallback == nullptr; ++pass) {
        Il2CppObject* type_arg = type_object;
        bool include_inactive = pass == 1;
        // il2cpp_runtime_invoke takes an array of pointers to argument storage:
        // even reference arguments are passed as &object, never the object
        // pointer itself (the generated invoker dereferences each slot).
        void* params[2] = {&type_arg, &include_inactive};
        Il2CppObject* array_object =
            invoke_object(g_find_objects_of_type, nullptr, params, "Object.FindObjectsOfType");
        if (array_object == nullptr) continue;

        auto* array = reinterpret_cast<Il2CppArray*>(array_object);
        const size_t count = g_api.array_length != nullptr ? g_api.array_length(array) : array->max_length;
        for (size_t i = 0; i < count; ++i) {
            Il2CppObject* button = array->items[i];
            if (button == nullptr) continue;

            Il2CppObject* transform = component_transform(button);
            if (transform == nullptr) continue;

            // In the revamp layout the SimpleButton lives under
            // widget_..._Missions/Content/simpleButton, so match the owning
            // widget among the button's ancestors rather than its parent only.
            if (find_ancestor_transform(transform, "MainMenuButtonBottom_Missions", 5) != nullptr) {
                return button;
            }
            if (fallback == nullptr &&
                find_ancestor_transform(transform, "MainMenuButtonBottom", 5) != nullptr) {
                fallback = button;
            }
        }
    }
    return fallback;
}

bool clear_object_field(Il2CppObject* object, const char* field_name) {
    void* field = g_api.class_get_field_from_name(g_simple_button_class, field_name);
    if (field == nullptr) return false;
    void* value = nullptr;
    g_api.field_set_value(object, field, &value);
    return true;
}

bool clear_int_field(Il2CppObject* object, const char* field_name) {
    void* field = g_api.class_get_field_from_name(g_simple_button_class, field_name);
    if (field == nullptr) return false;
    int32_t value = 0;
    g_api.field_set_value(object, field, &value);
    return true;
}

bool set_bool_field(Il2CppObject* object, const char* field_name, bool value) {
    void* field = g_api.class_get_field_from_name(g_simple_button_class, field_name);
    if (field == nullptr) return false;
    uint8_t stored = value ? 1 : 0;
    g_api.field_set_value(object, field, &stored);
    return true;
}

bool object_alive(Il2CppObject* object) {
    if (object == nullptr) return false;
    if (g_object_is_alive == nullptr) return true;
    Il2CppObject* object_arg = object;
    void* params[1] = {&object_arg};
    Il2CppObject* boxed =
        invoke_object(g_object_is_alive, nullptr, params, "Object.IsNativeObjectAlive");
    if (boxed == nullptr) return true;
    return *reinterpret_cast<const uint8_t*>(reinterpret_cast<const char*>(boxed) +
                                            sizeof(Il2CppObject)) != 0;
}

Il2CppObject* mods_button() {
    if (!g_mods_handle_valid || g_api.gchandle_get_target == nullptr) return nullptr;
    return g_api.gchandle_get_target(g_mods_handle);
}

void clear_mods_button() {
    if (g_mods_handle_valid && g_api.gchandle_free != nullptr) {
        g_api.gchandle_free(g_mods_handle);
    }
    g_mods_handle_valid = false;
    g_mods_handle = 0;
}

void store_mods_button(Il2CppObject* clone) {
    clear_mods_button();
    if (clone == nullptr) return;
    g_mods_handle = g_api.gchandle_new(clone, true);
    g_mods_handle_valid = true;
}

void create_button_impl() {
    Il2CppObject* source = find_source_button();
    if (source == nullptr) {
        if (!g_missing_source_logged) {
            g_missing_source_logged = true;
            log_write(SL_LOG_WARN, "unity_ui",
                      "main menu is visible but no bottom-bar SimpleButton was found");
        }
        return;
    }
    log_write(SL_LOG_INFO, "unity_ui", "cloning the game's Missions SimpleButton for MODS");

    Il2CppObject* source_arg = source;
    void* instantiate_params[1] = {&source_arg};
    Il2CppObject* clone =
        invoke_object(g_instantiate, nullptr, instantiate_params, "Object.Instantiate(SimpleButton)");
    if (clone == nullptr) {
        log_write(SL_LOG_WARN, "unity_ui", "could not clone the main-menu button");
        return;
    }

    Il2CppObject* clone_transform = component_transform(clone);
    Il2CppObject* source_transform = component_transform(source);
    Il2CppObject* source_widget =
        find_ancestor_transform(source_transform, "MainMenuButtonBottom_Missions", 5);
    if (source_widget == nullptr) {
        source_widget = find_ancestor_transform(source_transform, "MainMenuButtonBottom", 5);
    }
    Il2CppObject* container = source_widget != nullptr
                                  ? invoke_object(g_transform_get_parent, source_widget, nullptr,
                                                  "Transform.get_parent(widget)")
                                  : nullptr;
    if (clone_transform == nullptr || container == nullptr) {
        log_write(SL_LOG_WARN, "unity_ui", "could not find the bottom-bar container for the MODS button");
        return;
    }
    const bool clone_rect = is_rect_transform(clone_transform);
    log_write(SL_LOG_INFO, "unity_ui", "cloned SimpleButton; parenting it to the bottom bar");

    // Attach the clone to the top-right corner of the bottom-bar widget so it
    // sits just above the bar (bottom bars are 290 and 288 units tall in the
    // two live main-menu layouts) and slides away with the home screen.
    Il2CppObject* container_arg = container;
    bool world_position_stays = false;
    void* parent_params[2] = {&container_arg, &world_position_stays};
    invoke(g_transform_set_parent, clone_transform, parent_params, nullptr, "Transform.SetParent");

    if (clone_rect) {
        set_rect_vector(g_rect_set_anchor_min, clone_transform, 1.0f, 1.0f, "RectTransform.anchorMin");
        set_rect_vector(g_rect_set_anchor_max, clone_transform, 1.0f, 1.0f, "RectTransform.anchorMax");
        set_rect_vector(g_rect_set_pivot, clone_transform, 1.0f, 0.0f, "RectTransform.pivot");
    }

    // Keep the game's original button art and proportions. The two live
    // main-menu variants use different bottom-button sizes (294x246 and
    // 344x512), so copy the source widget's size and scale it to a height of
    // about 200 units; it stays right-aligned clear of the centred TapToPlay
    // prompt.
    Vector2 button_size{294.0f, 246.0f};
    if (g_rect_get_size_delta != nullptr && is_rect_transform(source_widget)) {
        Il2CppObject* boxed_size =
            invoke_object(g_rect_get_size_delta, source_widget, nullptr, "RectTransform.sizeDelta");
        Vector2 source_size{0.0f, 0.0f};
        if (read_boxed_vector2(boxed_size, &source_size) && source_size.x >= 80.0f &&
            source_size.x <= 2000.0f && source_size.y >= 80.0f && source_size.y <= 2000.0f) {
            button_size = source_size;
        }
    }
    float button_scale = 200.0f / button_size.y;
    if (button_scale > 0.85f) button_scale = 0.85f;
    if (button_scale < 0.42f) button_scale = 0.42f;

    if (clone_rect) {
        set_rect_vector(g_rect_set_size_delta, clone_transform, button_size.x, button_size.y,
                        "RectTransform.sizeDelta");
        set_rect_vector(g_rect_set_anchored_position, clone_transform, -28.0f, 12.0f,
                        "RectTransform.anchoredPosition");
    } else {
        log_write(SL_LOG_WARN, "unity_ui", "cloned MODS button has a non-RectTransform transform");
    }

    Vector3 scale{button_scale, button_scale, 1.0f};
    void* scale_params[1] = {&scale};
    invoke(g_transform_set_local_scale, clone_transform, scale_params, nullptr, "Transform.localScale");
    invoke(g_transform_set_as_last_sibling, clone_transform, nullptr, nullptr, "Transform.SetAsLastSibling");

    // The clone must not run the original bottom-bar action. Its own Clicked()
    // is intercepted below and opens the SurfLoader mod panel instead.
    clear_object_field(clone, "OnClick");
    clear_object_field(clone, "OnPressedStarted");
    clear_object_field(clone, "OnPressedEnded");
    clear_object_field(clone, "_delayedEventCoroutine");
    clear_int_field(clone, "_clickEventType");
    set_bool_field(clone, "_delayEventTriggering", false);
    set_bool_field(clone, "_isDisabled", false);

    Il2CppString* label = g_api.string_new("MODS");
    if (label != nullptr) {
        Il2CppObject* label_arg = reinterpret_cast<Il2CppObject*>(label);
        void* label_params[1] = {&label_arg};
        invoke(g_simple_button_set_label, clone, label_params, nullptr, "SimpleButton.SetLabel");
    }
    log_write(SL_LOG_INFO, "unity_ui", "relabelled the cloned button as MODS");

    Il2CppObject* clone_object = component_game_object(clone);
    if (clone_object != nullptr) {
        bool active = true;
        void* active_params[1] = {&active};
        invoke(g_game_object_set_active, clone_object, active_params, nullptr, "GameObject.SetActive");

        Il2CppString* name = g_api.string_new("SurfLoaderModsButton");
        if (name != nullptr) {
            Il2CppObject* name_arg = reinterpret_cast<Il2CppObject*>(name);
            void* name_params[1] = {&name_arg};
            invoke(g_object_set_name, clone_object, name_params, nullptr, "Object.set_name");
        }
    }

    store_mods_button(clone);
    log_write(SL_LOG_INFO, "unity_ui",
              "added native MODS button above the main-menu bottom bar (size %.0fx%.0f scale %.2f)",
              button_size.x, button_size.y, button_scale);
}

void create_button() {
    if (g_creating) return;
    Il2CppObject* existing = mods_button();
    if (existing != nullptr) {
        if (object_alive(existing)) return;
        log_write(SL_LOG_INFO, "unity_ui", "previous MODS button is gone; recreating it");
        clear_mods_button();
    }
    g_creating = true;
    create_button_impl();
    g_creating = false;
}

void on_button_clicked(void* self, const void* method_info) {
    Il2CppObject* button = mods_button();
    if (self != nullptr && button != nullptr && self == button) {
        // The clone is a plain SimpleButton with no game-side delegate; do not
        // run the original (Missions) click path for it. Just open our panel.
        log_write(SL_LOG_INFO, "unity_ui", "native MODS button tapped");
        ui::show_panel();
        return;
    }
    if (g_original_clicked != nullptr) g_original_clicked(self, method_info);
}

template <size_t Index>
void on_view_fully_shown_hook(void* self, const void* method_info) {
    HookedMethodFn original = g_view_originals[Index];
    if (original != nullptr) original(self, method_info);
    create_button();
}

template <size_t Index>
void on_destroy_hook(void* self, const void* method_info) {
    HookedMethodFn original = g_destroy_originals[Index];
    if (original != nullptr) original(self, method_info);
    clear_mods_button();
    g_missing_source_logged = false;
}

const HookedMethodFn kViewHookWrappers[kMaxSliceHooks] = {
    &on_view_fully_shown_hook<0>, &on_view_fully_shown_hook<1>,
    &on_view_fully_shown_hook<2>, &on_view_fully_shown_hook<3>,
    &on_view_fully_shown_hook<4>, &on_view_fully_shown_hook<5>,
    &on_view_fully_shown_hook<6>, &on_view_fully_shown_hook<7>,
};
const HookedMethodFn kDestroyHookWrappers[kMaxSliceHooks] = {
    &on_destroy_hook<0>, &on_destroy_hook<1>, &on_destroy_hook<2>, &on_destroy_hook<3>,
    &on_destroy_hook<4>, &on_destroy_hook<5>, &on_destroy_hook<6>, &on_destroy_hook<7>,
};

void* method_pointer(const void* method_info) {
    if (method_info == nullptr) return nullptr;
    auto* info = reinterpret_cast<const MethodInfo*>(method_info);
    return info->method_pointer != nullptr ? info->method_pointer : info->virtual_method_pointer;
}

bool target_already_hooked(void* target) {
    for (size_t i = 0; i < g_hooked_count; ++i) {
        if (g_hooked_targets[i] == target) return true;
    }
    return false;
}

void record_hook(void* target, void* original) {
    if (g_hooked_count < kMaxHooks) {
        g_hooked_targets[g_hooked_count] = target;
        g_hooked_originals[g_hooked_count] = original;
        ++g_hooked_count;
    }
}

bool hook_unique(const void* method_info, HookedMethodFn replacement, HookedMethodFn* original,
                 const char* name) {
    void* target = method_pointer(method_info);
    if (target == nullptr) {
        log_write(SL_LOG_WARN, "unity_ui", "%s has no native method pointer", name);
        return false;
    }
    if (target_already_hooked(target)) {
        for (size_t i = 0; i < g_hooked_count; ++i) {
            if (g_hooked_targets[i] == target) {
                if (original != nullptr) *original = reinterpret_cast<HookedMethodFn>(g_hooked_originals[i]);
                return true;
            }
        }
        return false;
    }
    if (g_hooked_count >= kMaxHooks) {
        log_write(SL_LOG_WARN, "unity_ui", "hook table full; skipping %s", name);
        return false;
    }
    void* trampoline = nullptr;
    if (hook_attach(target, reinterpret_cast<void*>(replacement), &trampoline) != 0 ||
        trampoline == nullptr) {
        log_write(SL_LOG_WARN, "unity_ui", "could not hook %s", name);
        return false;
    }
    if (original != nullptr) *original = reinterpret_cast<HookedMethodFn>(trampoline);
    record_hook(target, trampoline);
    log_write(SL_LOG_INFO, "unity_ui", "hooked %s at %p", name, target);
    return true;
}

bool hook_slice_method(const void* method_info, HookedMethodFn replacement, HookedMethodFn* original,
                       const char* name) {
    void* target = method_pointer(method_info);
    if (target == nullptr) {
        log_write(SL_LOG_WARN, "unity_ui", "%s has no native method pointer", name);
        return false;
    }
    // Returning false on an already-hooked target keeps the caller's
    // wrapper/trampoline slot counter in sync with the hook that actually
    // owns this target.
    if (target_already_hooked(target)) return false;
    if (g_hooked_count >= kMaxHooks) {
        log_write(SL_LOG_WARN, "unity_ui", "hook table full; skipping %s", name);
        return false;
    }
    void* trampoline = nullptr;
    if (hook_attach(target, reinterpret_cast<void*>(replacement), &trampoline) != 0 ||
        trampoline == nullptr) {
        log_write(SL_LOG_WARN, "unity_ui", "could not hook %s", name);
        return false;
    }
    if (original != nullptr) *original = reinterpret_cast<HookedMethodFn>(trampoline);
    record_hook(target, trampoline);
    log_write(SL_LOG_INFO, "unity_ui", "hooked %s at %p", name, target);
    return true;
}

bool install_hooks() {
    const void* clicked = method(g_simple_button_class, "Clicked", 0);
    if (!hook_unique(clicked, &on_button_clicked, &g_original_clicked, "SimpleButton.Clicked")) {
        return false;
    }

    // The home screen can be any of the main-menu slice variants depending on
    // the player's state (revamp, city, season pass, onboarding, FTUE). Hook
    // every implementation of ViewFullyShown / OnDestroy in that family. Each
    // hooked target gets its own wrapper/trampoline pair so the original code
    // always runs with the right class implementation and `this` object.
    const char* shown_classes[] = {"MainMenuSlice", "BaseMainMenuSlice", "MainMenuOnboardingSlice",
                                   "SeasonPassMainMenuSlice"};
    for (const char* class_name : shown_classes) {
        void* klass = find_class(g_game_image, "SYBO.Subway", class_name);
        const void* shown = method(klass, "ViewFullyShown", 0);
        if (shown == nullptr || g_view_hook_count >= kMaxSliceHooks) {
            log_write(SL_LOG_WARN, "unity_ui", "%s.ViewFullyShown is unavailable", class_name);
            continue;
        }
        char label[64];
        snprintf(label, sizeof(label), "%s.ViewFullyShown", class_name);
        if (hook_slice_method(shown, kViewHookWrappers[g_view_hook_count],
                              &g_view_originals[g_view_hook_count], label)) {
            ++g_view_hook_count;
        }
    }

    const char* destroy_classes[] = {"MainMenuSlice", "BaseMainMenuSlice", "MainMenuFTUE_Slice",
                                     "SeasonPassMainMenuSlice"};
    for (const char* class_name : destroy_classes) {
        void* klass = find_class(g_game_image, "SYBO.Subway", class_name);
        const void* destroyed = method(klass, "OnDestroy", 0);
        if (destroyed == nullptr || g_destroy_hook_count >= kMaxSliceHooks) {
            log_write(SL_LOG_WARN, "unity_ui", "%s.OnDestroy is unavailable", class_name);
            continue;
        }
        char label[64];
        snprintf(label, sizeof(label), "%s.OnDestroy", class_name);
        if (hook_slice_method(destroyed, kDestroyHookWrappers[g_destroy_hook_count],
                              &g_destroy_originals[g_destroy_hook_count], label)) {
            ++g_destroy_hook_count;
        }
    }

    return g_view_hook_count > 0 && g_destroy_hook_count > 0;
}

}  // namespace

void install() {
    if (g_hooked) return;

    bool waited_for_runtime = false;
    for (int attempt = 0; attempt < 600; ++attempt) {
        if (!load_api()) {
            usleep(100000);
            continue;
        }

        // libil2cpp.so is mapped slightly before Unity finishes calling
        // il2cpp_init(). Metadata lookups used here need no IL2CPP thread
        // attachment (the loader thread never invokes managed code); this
        // thread only waits for the domain and its assemblies to appear.
        if (!waited_for_runtime) {
            waited_for_runtime = true;
            usleep(750000);
        }

        void* domain = g_api.domain_get();
        if (domain == nullptr) {
            usleep(100000);
            continue;
        }
        size_t assembly_count = 0;
        const void** assemblies = g_api.domain_get_assemblies(domain, &assembly_count);
        if (assemblies == nullptr || assembly_count == 0) {
            usleep(100000);
            continue;
        }
        if (resolve_classes()) break;
        usleep(100000);
    }

    const bool ready_classes = g_api_loaded && resolve_classes();
    if (!ready_classes) {
        if (g_object_class == nullptr) {
            log_write(SL_LOG_WARN, "unity_ui",
                      "IL2CPP UI classes never became available; native MODS button disabled");
        } else {
            log_write(SL_LOG_WARN, "unity_ui",
                      "one or more Unity/SYBO UI methods could not be resolved; native MODS button disabled");
        }
        return;
    }

    // Let the game's main thread finish il2cpp_init() before patching game
    // code. Hook installation itself only touches metadata and code bytes; the
    // managed calls (clone, find, label) happen later from the game's own main
    // thread inside the ViewFullyShown hook, when the runtime is fully up.
    usleep(1000000);

    if (install_hooks()) {
        g_hooked = true;
        log_write(SL_LOG_INFO, "unity_ui", "native MODS button hooks installed");
    } else {
        log_write(SL_LOG_WARN, "unity_ui", "native MODS button hooks could not be installed");
    }
}

}  // namespace unity_ui
}  // namespace sl
