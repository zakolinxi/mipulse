#pragma once
#include <algorithm>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

namespace wire {
// Consume one Unicode scalar; 0 = incomplete, invalid sequences consume one replacement.
inline size_t read(std::string_view s, uint32_t &v) {
    if (s.empty()) return 0;
    unsigned c = static_cast<unsigned char>(s[0]);
    if (c < 128) { v = c; return 1; }
    size_t n = c >= 0xc2 && c <= 0xdf ? 2 : c >= 0xe0 && c <= 0xef ? 3 : c >= 0xf0 && c <= 0xf4 ? 4 : 0;
    v = 0xfffd;
    if (!n) return 1;
    unsigned cp = c & (0x7f >> n);
    for (size_t i = 1; i < n; ++i) {
        if (i == s.size()) return 0;
        unsigned b = static_cast<unsigned char>(s[i]);
        if ((b & 0xc0) != 0x80) return 1;
        cp = (cp << 6) | (b & 63);
    }
    if ((n == 3 && cp < 0x800) || (n == 4 && cp < 0x10000) || cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff)) return 1;
    v = cp; return n;
}
// Only hold a suffix that can actually become a stop marker on the next token.
inline size_t possibleStopSuffix(std::string_view text, const std::vector<std::string> &stops) {
    size_t hold = 0;
    for (const auto &stop : stops) {
        if (stop.empty()) continue;
        for (size_t n = std::min(text.size(),stop.size()-1); n > hold; --n) {
            if (text.compare(text.size()-n,n,stop,0,n)==0) { hold=n; break; }
        }
    }
    return hold;
}
inline size_t releasePrefix(std::string_view s, size_t hold) {
    const size_t limit = s.size() - std::min(hold, s.size());
    size_t i = 0; uint32_t cp;
    while (i < limit) { size_t n = read(s.substr(i), cp); if (!n || n > limit-i) break; i += n; }
    return i;
}
inline void append(std::string &s, uint32_t cp) {
    if (cp < 128) { s += char(cp); return; }
    int shift = cp <= 0x7ff ? 6 : cp <= 0xffff ? 12 : 18;
    s += char((shift == 6 ? 0xc0 : shift == 12 ? 0xe0 : 0xf0) | (cp >> shift));
    while ((shift -= 6) >= 0) s += char(0x80 | ((cp >> shift) & 63));
}
}
