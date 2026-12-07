#pragma once
#include "jinja/parser.h"

// Compile the GGUF's reasoning template once per loaded model. The legacy
// llama_chat_apply_template API cannot pass the boolean enable_thinking.
class ThinkingTemplate {
    const std::string source;
    jinja::program program;
public:
    explicit ThinkingTemplate(std::string text) : source(std::move(text)),
        program(jinja::parse_from_tokens(jinja::lexer{}.tokenize(source))) {}

    std::string render(const std::vector<std::string> &roles, const std::vector<std::string> &contents,
                       bool addAssistant, bool thinking, const std::string &bos, const std::string &eos) const {
        using namespace jinja;
        context ctx(source);
        auto messages = mk_val<value_array>();
        for (size_t i = 0; i < roles.size(); ++i) {
            auto msg = mk_val<value_object>();
            msg->insert("role", mk_val<value_string>(roles[i]));
            msg->insert("content", mk_val<value_string>(contents[i]));
            messages->push_back(msg);
        }
        ctx.set_val("messages", messages);
        ctx.set_val("add_generation_prompt", mk_val<value_bool>(addAssistant));
        ctx.set_val("enable_thinking", mk_val<value_bool>(thinking));
        ctx.set_val("bos_token", mk_val<value_string>(bos));
        ctx.set_val("eos_token", mk_val<value_string>(eos));
        runtime rt(ctx);
        return runtime::gather_string_parts(rt.execute(program))->as_string().str();
    }
};
