#include "pattern.h"

#include <cctype>
#include <cstring>
#include <sstream>

namespace sl {
namespace {

int hex_value(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

bool token_to_byte(const std::string& token, PatternByte* out) {
    if (token.empty() || token.size() > 2) return false;
    if (token.size() == 1) {
        if (token[0] != '?') return false;
        out->value = 0;
        out->mask = 0;
        return true;
    }

    uint8_t value = 0;
    uint8_t mask = 0;
    for (int i = 0; i < 2; ++i) {
        char c = token[static_cast<size_t>(i)];
        int shift = (1 - i) * 4;
        if (c == '?') continue;
        int nibble = hex_value(c);
        if (nibble < 0) return false;
        value |= static_cast<uint8_t>(nibble << shift);
        mask |= static_cast<uint8_t>(0x0F << shift);
    }
    out->value = value;
    out->mask = mask;
    return true;
}

inline bool matches_at(const uint8_t* candidate, const PatternByte* pattern, size_t count) {
    for (size_t i = 0; i < count; ++i) {
        if ((candidate[i] & pattern[i].mask) != pattern[i].value) return false;
    }
    return true;
}

}  // namespace

bool compile_pattern(const char* text, std::vector<PatternByte>* out) {
    if (text == nullptr || out == nullptr) return false;
    out->clear();

    std::istringstream stream(text);
    std::string token;
    while (stream >> token) {
        PatternByte byte;
        if (!token_to_byte(token, &byte)) {
            out->clear();
            return false;
        }
        out->push_back(byte);
        if (out->size() > 1024) {
            out->clear();
            return false;
        }
    }
    return !out->empty();
}

uintptr_t scan_module_pattern(const Module& module, const std::vector<PatternByte>& pattern) {
    if (pattern.empty()) return 0;
    const size_t pattern_size = pattern.size();
    const PatternByte* pat = pattern.data();

    for (const Segment& segment : module.segments) {
        if (!segment.readable || segment.length < pattern_size) continue;
        const uint8_t* start = reinterpret_cast<const uint8_t*>(segment.start);
        const uint8_t* end = start + segment.length;
        const size_t limit = segment.length - pattern_size;

        if (pat[0].mask == 0xFF) {
            // Common case: fixed first byte, use memchr to skip quickly.
            const uint8_t* cursor = start;
            while (cursor <= end - pattern_size) {
                const void* found = memchr(cursor, pat[0].value, static_cast<size_t>(end - cursor));
                if (found == nullptr) break;
                const uint8_t* candidate = static_cast<const uint8_t*>(found);
                if (static_cast<size_t>(candidate - start) > limit) break;
                if (matches_at(candidate, pat, pattern_size)) {
                    return reinterpret_cast<uintptr_t>(candidate);
                }
                cursor = candidate + 1;
            }
        } else {
            for (size_t i = 0; i <= limit; ++i) {
                if ((start[i] & pat[0].mask) != pat[0].value) continue;
                if (matches_at(start + i, pat, pattern_size)) {
                    return reinterpret_cast<uintptr_t>(start + i);
                }
            }
        }
    }
    return 0;
}

}  // namespace sl
