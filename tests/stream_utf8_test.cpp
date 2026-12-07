#include "../app/src/main/cpp/stream_utf8.h"
#include <cassert>
int main() {
    const std::vector<std::string> stops = {"<|im_end|>", u8"\n用户："};
    assert(wire::possibleStopSuffix(u8"好",stops)==0);
    const std::string answer=u8"第一段 😺";
    for(const auto &stop : stops) {
        std::string pending=answer;
        const auto available=wire::releasePrefix(pending,wire::possibleStopSuffix(pending,stops));
        assert(available==answer.size()); // first text is visible before EOG
        pending.erase(0,available);
        for(size_t i=0;i+1<stop.size();++i) {
            pending+=stop[i]; assert(wire::releasePrefix(pending,wire::possibleStopSuffix(pending,stops))==0);
        }
        pending+=stop.back(); assert(pending==stop);
    }
    assert(wire::possibleStopSuffix("<|im_x",stops)==0); // a non-match must not stay buffered
    assert(wire::releasePrefix(u8"春夏秋冬",10)==0);
    std::string text=u8"a春😺夏秋冬b";
    for(size_t cut=0;cut<=text.size();++cut) {
        std::string_view buf(text.data(),cut);
        for(size_t hold=0;hold<=12;hold++) {
            size_t n=wire::releasePrefix(buf,hold);
            assert(n<=cut-std::min(hold,cut));
            size_t i=0; while(i<n) { uint32_t c; size_t k=wire::read(buf.substr(i,n-i),c); assert(k && c!=0xfffd); i+=k; }
        }
    }
    std::string out; wire::append(out,0x1f63a); assert(out==u8"😺");
    uint32_t cp; assert(wire::read("\xf0\x9f",cp)==0);
    assert(wire::read("\xff",cp)==1 && cp==0xfffd);
}
