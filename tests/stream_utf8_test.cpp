#include "../app/src/main/cpp/stream_utf8.h"
#include <cassert>
int main() {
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
