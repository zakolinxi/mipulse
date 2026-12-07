// Host test for the exact renderer used by JNI; no model weights are required.
#include "../app/src/main/cpp/thinking_template.h"
#include <cassert>
#include <cstdlib>
#include <fstream>
#include <iterator>

// Standalone harness: common/json.cpp needs ggml's assertion failure hook only.
extern "C" void ggml_abort(const char *, int, const char *, ...) { std::abort(); }

int main(int argc, char **argv) {
    std::string src = "{% for m in messages %}{{m.role}}:{{m.content}};{% endfor %}"
        "{% if add_generation_prompt %}assistant:{% if enable_thinking is false %}<think>\\n\\n</think>{% endif %}{% endif %}";
    if (argc == 2) {
        std::ifstream in(argv[1], std::ios::binary); assert(in.good());
        src.assign(std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>());
    }
    ThinkingTemplate model(src);
    const std::vector<std::string> roles{"system","user","assistant","user"};
    const std::vector<std::string> content{"You are helpful","hello","hello back","NEXT_TURN"};
    auto off = model.render(roles,content,true,false,"","");
    auto on  = model.render(roles,content,true,true,"","");
    auto withoutPrefix = model.render(roles,content,false,false,"","");
    assert(off != on);
    auto tail = [](const std::string &s) { auto pos=s.rfind("NEXT_TURN"); assert(pos!=s.npos); return s.substr(pos); };
    assert(tail(off).find("</think>") != off.npos);
    assert(tail(on).find("</think>") == on.npos);
    assert(tail(withoutPrefix).find("</think>") == withoutPrefix.npos);
}
