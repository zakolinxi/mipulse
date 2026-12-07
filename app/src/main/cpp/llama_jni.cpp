// 澎湃智聊 · llama.cpp JNI 桥
// 设计要点：
//  1) KV 前缀缓存复用：只对新增后缀 decode，历史前缀不重算（长对话二次提问几乎零 prefill）
//  2) Kotlin 对最终模板做精确预算；native 再检查边界，绝不静默裁掉 prompt 开头
//  3) 查找式投机解码：n-gram 草稿 + 单次批量校验，近贪心场景一次 decode 产出多 token
//  4) 语法约束(GBNF)/停止串在 native 收束，直接砍掉无效输出 token
//  5) 流式 UTF-8 切分 + 停止串回溯窗口，避免多字节字符被劈开或残留尾巴

#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "stream_utf8.h"
#include "thinking_template.h"

#define TAG "MiPulseNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

constexpr int REASON_EOG = 0;
constexpr int REASON_MAX = 1;
constexpr int REASON_STOP = 2;
constexpr int REASON_CANCEL = 3;
constexpr int REASON_ERROR = 4;

// 与 Kotlin 侧 GenConfig.toNative() 的数组下标严格一致
enum CfgIdx {
    C_MAXTOK = 0, C_TEMP, C_TOPK, C_TOPP, C_MINP,
    C_REP, C_REPLAST, C_SEED, C_LOOKUP, C_LOOKUPN, C_LEN
};

struct ModelBox {
    llama_model * model = nullptr;
    const llama_vocab * vocab = nullptr;
    std::string desc;
    std::unique_ptr<ThinkingTemplate> thinkingTemplate;
    int n_ctx_train = 0;
    int n_layer = 0;
    // 纯注意力结构才能按区间裁剪 KV；混合/循环模型只能整体重置
    bool attn_only = true;
};

struct Session {
    ModelBox * box = nullptr;
    llama_context * ctx = nullptr;
    llama_batch_ext * batch = nullptr;
    llama_seq_id seq = 0;
    int n_ctx = 0;
    llama_pos n_past = 0;
    std::vector<llama_token> hist;
    std::mutex mu;
    std::atomic<bool> cancel{false};
};

inline Session * asSession(jlong h) { return reinterpret_cast<Session *>(h); }
inline ModelBox * asModel(jlong h) { return reinterpret_cast<ModelBox *>(h); }

std::string fromJava(JNIEnv *env, jstring text) {
    std::string out;
    const jchar *u = env->GetStringChars(text, nullptr);
    if (!u) return out;
    const int n = env->GetStringLength(text);
    for (int i=0; i<n; ++i) {
        uint32_t c = u[i];
        if (c >= 0xd800 && c <= 0xdbff && i+1<n && u[i+1]>=0xdc00 && u[i+1]<=0xdfff)
            c = 0x10000 + ((c-0xd800)<<10) + (u[++i]-0xdc00);
        else if (c>=0xd800 && c<=0xdfff) c = 0xfffd;
        wire::append(out,c);
    }
    env->ReleaseStringChars(text,u);
    return out;
}
jstring newString(JNIEnv *env, std::string_view s) {
    std::vector<jchar> out;
    while (!s.empty()) {
        uint32_t c = 0xfffd; size_t n = wire::read(s,c);
        if (!n) { c = 0xfffd; n = s.size(); }
        if (c<0x10000) out.push_back(c);
        else { c-=0x10000; out.push_back(0xd800+(c>>10)); out.push_back(0xdc00+(c&1023)); }
        s.remove_prefix(n);
    }
    return env->NewString(out.empty() ? reinterpret_cast<const jchar*>(u"") : out.data(), out.size());
}
std::string pieceText(const llama_vocab *v, llama_token t) {
    // Some tokenizers mark these delimiters CONTROL: with special=false
    // their pieces are empty and the next layer would see only the private text.
    char small[128]; int k = llama_token_to_piece(v,t,small,sizeof(small),0,false);
    if (k == 0) {
        const char *name = llama_vocab_get_text(v,t);
        if (name && (!strcmp(name,"<think>") || !strcmp(name,"</think>"))) return name;
    }
    if (k >= 0) return std::string(small, k);
    std::string result(-k, '\0');
    k = llama_token_to_piece(v,t,result.data(),result.size(),0,false);
    if (k < 0) return {};
    result.resize(k); return result;
}

struct JniSink {
    JNIEnv * env = nullptr;
    jobject obj = nullptr;
    jmethodID mPiece = nullptr;
    jmethodID mPhase = nullptr;
    jmethodID mDone = nullptr;
    bool ok = false;

    bool bind(JNIEnv * e, jobject o) {
        env = e; obj = o;
        if (!obj) return false;

        // 优先按接口类查方法 ID：实现类是 R8 生成的匿名类（$generate$2$sink$1），
        // 按对象类查在裁剪/重命名后容易失配。查不到再退回对象类。
        jclass iface = e->FindClass("com/mipulse/ai/engine/LlamaBridge$TokenSink");
        if (e->ExceptionCheck()) { e->ExceptionClear(); iface = nullptr; }
        jclass cls = iface ? iface : e->GetObjectClass(obj);

        // 注意描述符必须与 Kotlin 声明逐字对应：onDone(stats: DoubleArray, reason: Int) =>
        // "([DI)V"。一旦写错，GetMethodID 会挂起 NoSuchMethodError 并逃到 Java 层。
        mPiece = e->GetMethodID(cls, "onPiece", "(Ljava/lang/String;)Z");
        if (e->ExceptionCheck()) e->ExceptionClear();
        mPhase = e->GetMethodID(cls, "onPhase", "(ILjava/lang/String;)V");
        if (e->ExceptionCheck()) e->ExceptionClear();
        mDone  = e->GetMethodID(cls, "onDone", "([DI)V");
        if (e->ExceptionCheck()) e->ExceptionClear();

        ok = mPiece && mPhase && mDone;
        e->DeleteLocalRef(cls);
        if (!ok) LOGE("TokenSink 绑定失败：onPiece=%p onPhase=%p onDone=%p", (void *) mPiece, (void *) mPhase, (void *) mDone);
        return ok;
    }

    bool piece(const std::string & text) {
        if (!ok || text.empty()) return true;
        jstring js = newString(env, text);
        jboolean keep = env->CallBooleanMethod(obj, mPiece, js);
        env->DeleteLocalRef(js);
        if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
        return keep == JNI_TRUE;
    }

    void phase(int code, const std::string & info) {
        if (!ok) return;
        jstring js = newString(env, info);
        env->CallVoidMethod(obj, mPhase, (jint) code, js);
        env->DeleteLocalRef(js);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

    void done(const std::vector<double> & stats, int reason) {
        if (!ok || !mDone) return;
        jdoubleArray arr = env->NewDoubleArray((jsize) stats.size());
        env->SetDoubleArrayRegion(arr, 0, (jsize) stats.size(), stats.data());
        env->CallVoidMethod(obj, mDone, arr, (jint) reason);
        env->DeleteLocalRef(arr);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
};

// 分批把 tokens 写入 KV，仅在最后一个位置取 logits
int evalTokens(Session * s, const llama_token * toks, int n, bool logitsLast) {
    const int n_batch = (int) llama_n_batch(s->ctx);
    int done = 0;
    while (done < n) {
        int chunk = std::min(n_batch, n - done);
        llama_batch_ext_clear(s->batch);
        for (int i = 0; i < chunk; ++i) {
            int idx = llama_batch_ext_add_token(s->batch, s->seq, toks[done + i]);
            if (idx < 0) return -1;
            llama_pos p = s->n_past + i;
            if (!llama_batch_ext_set_pos(s->batch, idx, &p)) return -1;
            llama_batch_ext_set_output_logits(s->batch, idx, logitsLast && (done + i == n - 1));
        }
        int rc = llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch);
        if (rc != 0) return rc;
        s->hist.insert(s->hist.end(), toks + done, toks + done + chunk);
        s->n_past += chunk;
        done += chunk;
        if (s->cancel.load()) return 2;
    }
    return 0;
}

// 用尾部 m 个 token 在历史中查找可复用的延续，作为投机草稿
int proposeDrafts(const std::vector<llama_token> & h, int maxN, std::vector<llama_token> & out) {
    out.clear();
    if (maxN <= 0 || h.size() < 10) return 0;
    int m = 4;
    if (h.size() < (size_t) m + 3) m = 2;
    size_t start = h.size() - m;
    for (long i = (long) start - 1; i >= (long) m - 1; --i) {
        bool eq = true;
        for (int k = 0; k < m; ++k) {
            if (h[(size_t) (i - m + 1 + k)] != h[start + k]) { eq = false; break; }
        }
        if (!eq) continue;
        size_t from = (size_t) i + 1;
        for (int k = 0; k < maxN && from + k < start; ++k) out.push_back(h[from + k]);
        return (int) out.size();
    }
    return 0;
}

jintArray toJIntArray(JNIEnv * env, const std::vector<llama_token> & v) {
    jintArray arr = env->NewIntArray((jsize) v.size());
    if (!v.empty()) env->SetIntArrayRegion(arr, 0, (jsize) v.size(), reinterpret_cast<const jint *>(v.data()));
    return arr;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeBackendInfo(JNIEnv * env, jobject) {
    char buf[512];
    snprintf(buf, sizeof(buf),
             "{\"llama\":\"%s\",\"gpu_offload\":%s,\"mmap\":%s,\"mlock\":%s}",
             llama_version(),
             llama_supports_gpu_offload() ? "true" : "false",
             llama_supports_mmap() ? "true" : "false",
             llama_supports_mlock() ? "true" : "false");
    return env->NewStringUTF(buf);
}

JNIEXPORT jlong JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeLoadModel(
        JNIEnv * env, jobject, jstring path, jint nGpuLayers, jboolean useMmap, jboolean useMlock) {
    const auto cpath = fromJava(env,path);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = nGpuLayers;
    // v1.x 用 load_mode 取代了 use_mmap/use_mlock 两个布尔
    if (useMmap && useMlock) mp.load_mode = LLAMA_LOAD_MODE_MMAP_MLOCK;
    else if (useMmap)        mp.load_mode = LLAMA_LOAD_MODE_MMAP;
    else if (useMlock)       mp.load_mode = LLAMA_LOAD_MODE_MLOCK;
    else                     mp.load_mode = LLAMA_LOAD_MODE_NONE;
    mp.check_tensors = false;

    llama_model * model = llama_model_load_from_file(cpath.c_str(), mp);
    if (!model) { LOGE("model load failed"); return 0; }

    auto * box = new ModelBox();
    box->model = model;
    box->vocab = llama_model_get_vocab(model);
    box->n_ctx_train = llama_model_n_ctx_train(model);
    box->n_layer = llama_model_n_layer(model);
    box->attn_only = !(llama_model_is_recurrent(model) || llama_model_is_hybrid(model));

    char desc[256] = {0};
    llama_model_desc(model, desc, sizeof(desc));
    box->desc = desc;
    LOGI("model loaded: %s | ctx_train=%d layers=%d", desc, box->n_ctx_train, box->n_layer);
    return reinterpret_cast<jlong>(box);
}

JNIEXPORT void JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeFreeModel(JNIEnv *, jobject, jlong h) {
    auto * box = asModel(h);
    if (!box) return;
    if (box->model) llama_model_free(box->model);
    delete box;
}

JNIEXPORT jstring JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeModelDesc(JNIEnv * env, jobject, jlong h) {
    auto * box = asModel(h);
    return newString(env, box ? box->desc : std::string());
}

JNIEXPORT jlong JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeModelBytes(JNIEnv *, jobject, jlong h) {
    return static_cast<jlong>(llama_model_size(asModel(h)->model));
}

JNIEXPORT jint JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeModelCtxTrain(JNIEnv *, jobject, jlong h) {
    auto * box = asModel(h);
    return box ? box->n_ctx_train : 0;
}

JNIEXPORT jint JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeModelLayers(JNIEnv *, jobject, jlong h) {
    auto * box = asModel(h);
    return box ? box->n_layer : 0;
}

JNIEXPORT jlong JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeCreateSession(
        JNIEnv *, jobject, jlong modelH, jint nCtx, jint nThreads, jint nThreadsBatch,
        jint nBatch, jint nUbatch, jint kvType, jboolean flashAttn) {
    auto * box = asModel(modelH);
    if (!box) return 0;

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) nCtx;
    cp.n_batch = (uint32_t) std::max(32, nBatch);
    cp.n_ubatch = (uint32_t) std::max(32, std::min(nBatch, nUbatch));
    cp.n_threads = nThreads;
    cp.n_threads_batch = nThreadsBatch;
    cp.n_seq_max = 1;
    cp.offload_kqv = true;
    cp.no_perf = true;
    cp.flash_attn_type = flashAttn ? LLAMA_FLASH_ATTN_TYPE_AUTO : LLAMA_FLASH_ATTN_TYPE_DISABLED;
    cp.type_k = (kvType == 8) ? GGML_TYPE_Q8_0 : GGML_TYPE_F16;
    cp.type_v = (kvType == 8) ? GGML_TYPE_Q8_0 : GGML_TYPE_F16;

    llama_context * ctx = llama_init_from_model(box->model, cp);
    if (!ctx) { LOGE("context create failed n_ctx=%d", nCtx); return 0; }

    auto * s = new Session();
    s->box = box;
    s->ctx = ctx;
    s->n_ctx = (int) llama_n_ctx(ctx);
    s->batch = llama_batch_ext_init(ctx);
    if (!s->batch) { llama_free(ctx); delete s; return 0; }
    LOGI("session created n_ctx=%d threads=%d/%d", s->n_ctx, nThreads, nThreadsBatch);
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeFreeSession(JNIEnv *, jobject, jlong h) {
    auto * s = asSession(h);
    if (!s) return;
    s->cancel.store(true);
    if (s->batch) llama_batch_ext_free(s->batch);
    if (s->ctx) llama_free(s->ctx);
    delete s;
}

JNIEXPORT jlong JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeKvBytesPerToken(JNIEnv *, jobject, jlong h, jboolean q8) {
    auto *m=asModel(h)->model;
    int64_t width=(int64_t)llama_model_n_embd(m)*llama_model_n_head_kv(m)/std::max(1,llama_model_n_head(m));
    return std::max<int64_t>(1,2LL*llama_model_n_layer(m)*width*(q8 ? 34 : 64)/32);
}
JNIEXPORT void JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeClearCancel(JNIEnv *, jobject, jlong h) {
    asSession(h)->cancel.store(false);
}

JNIEXPORT void JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeCancel(JNIEnv *, jobject, jlong h) {
    auto * s = asSession(h);
    if (s) s->cancel.store(true);
}

JNIEXPORT void JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeResetSession(JNIEnv *, jobject, jlong h) {
    auto * s = asSession(h);
    if (!s) return;
    std::lock_guard<std::mutex> lk(s->mu);
    llama_memory_clear(llama_get_memory(s->ctx), true);
    s->n_past = 0;
    s->hist.clear();
    s->cancel.store(false);
}

JNIEXPORT jint JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeSessionCapacity(JNIEnv *, jobject, jlong h) {
    return (jint)llama_n_ctx_seq(asSession(h)->ctx);
}

JNIEXPORT jint JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeCachedTokens(JNIEnv *, jobject, jlong h) {
    auto * s = asSession(h);
    return s ? (jint) s->hist.size() : 0;
}

JNIEXPORT jintArray JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeTokenize(
        JNIEnv * env, jobject, jlong h, jstring text, jboolean addSpecial) {
    auto * s = asSession(h);
    if (!s) return env->NewIntArray(0);
    const auto bytes = fromJava(env,text); const char *c = bytes.data();
    int32_t len = (int32_t) bytes.size();
    int n = -llama_tokenize(s->box->vocab, c, len, nullptr, 0, addSpecial, true);
    if (n < 1) n = 1;
    std::vector<llama_token> toks((size_t) n + 8);
    int got = llama_tokenize(s->box->vocab, c, len, toks.data(), (int32_t) toks.size(), addSpecial, true);
    if (got < 0) got = 0;
    toks.resize((size_t) got);
    return toJIntArray(env, toks);
}

JNIEXPORT jint JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeTokenCount(
        JNIEnv * env, jobject, jlong h, jstring text, jboolean addSpecial) {
    auto * s = asSession(h);
    if (!s) return 0;
    const auto bytes = fromJava(env,text); const char *c = bytes.data();
    int n = -llama_tokenize(s->box->vocab, c, (int32_t) bytes.size(), nullptr, 0, addSpecial, false);
    return n > 0 ? n : 0;
}

JNIEXPORT jstring JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeDetokenize(
        JNIEnv * env, jobject, jlong h, jintArray ids) {
    auto * s = asSession(h);
    if (!s) return env->NewStringUTF("");
    jsize n = env->GetArrayLength(ids);
    std::vector<llama_token> toks((size_t) std::max(0, (int) n));
    if (n > 0) env->GetIntArrayRegion(ids, 0, n, reinterpret_cast<jint *>(toks.data()));
    std::string out;
    for (auto t : toks) out += pieceText(s->box->vocab, t);
    return newString(env, out);
}

JNIEXPORT jstring JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeApplyChatTemplate(
        JNIEnv * env, jobject, jlong h, jobjectArray roles, jobjectArray contents, jboolean addAss, jboolean thinking) {
    auto * s = asSession(h);
    if (!s) return env->NewStringUTF("");
    jsize n = env->GetArrayLength(roles);

    std::vector<std::string> rs((size_t) n), cs((size_t) n);
    std::vector<llama_chat_message> msgs((size_t) n);
    for (jsize i = 0; i < n; ++i) {
        auto jr = (jstring) env->GetObjectArrayElement(roles, i);
        auto jc = (jstring) env->GetObjectArrayElement(contents, i);
        rs[i] = fromJava(env,jr); cs[i] = fromJava(env,jc);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jc);
        msgs[i].role = rs[i].c_str();
        msgs[i].content = cs[i].c_str();
    }

    const char * tmpl = llama_model_chat_template(s->box->model, nullptr);
    if (tmpl && (strstr(tmpl,"enable_thinking") || strstr(tmpl,"<think>"))) {
        try {
            if (!s->box->thinkingTemplate) s->box->thinkingTemplate = std::make_unique<ThinkingTemplate>(tmpl);
            const auto *v = s->box->vocab;
            auto special = [v](llama_token id) -> std::string {
                const char *p = id == LLAMA_TOKEN_NULL ? nullptr : llama_vocab_get_text(v,id);
                return p ? p : "";
            };
            auto text = s->box->thinkingTemplate->render(rs,cs,addAss,thinking,
                special(llama_vocab_bos(v)),special(llama_vocab_eos(v)));
            return newString(env,text);
        } catch (const std::exception &) {
            LOGE("Cannot render reasoning template");
            env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Cannot render this model's reasoning template");
            return nullptr;
        }
    }
    int32_t need = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), addAss, nullptr, 0);
    if (need <= 0) {
        std::string manual;
        for (jsize i = 0; i < n; ++i) {
            manual += "<|im_start|>" + rs[i] + "\n" + cs[i] + "<|im_end|>\n";
        }
        if (addAss) manual += "<|im_start|>assistant\n";
        return newString(env, manual);
    }
    std::vector<char> buf((size_t) need + 64, 0);
    int32_t got = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), addAss, buf.data(), (int32_t) buf.size());
    if (got < 0) got = 0;
    return newString(env, std::string(buf.data(), (size_t) got));
}

JNIEXPORT jint JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeEvalPrompt(JNIEnv * env, jobject, jlong h, jintArray ids) {
    auto * s = asSession(h);
    if (!s) return -1;
    std::lock_guard<std::mutex> lk(s->mu);
    s->cancel.store(false);
    jsize n = env->GetArrayLength(ids);
    std::vector<llama_token> toks((size_t) n);
    if (n > 0) env->GetIntArrayRegion(ids, 0, n, reinterpret_cast<jint *>(toks.data()));
    if (s->n_past + n > s->n_ctx - 2) return -2;
    return evalTokens(s, toks.data(), (int) n, true);
}

JNIEXPORT void JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeGenerate(
        JNIEnv * env, jobject, jlong h, jintArray promptIds, jdoubleArray cfgArr,
        jstring grammar, jobjectArray stops, jobject sinkObj) {
    auto * s = asSession(h);
    if (!s) return;

    std::lock_guard<std::mutex> lk(s->mu);

    std::vector<jdouble> cfg;
    if (cfgArr) {
        jsize cn = env->GetArrayLength(cfgArr);
        cfg.resize((size_t) cn);
        env->GetDoubleArrayRegion(cfgArr, 0, cn, cfg.data());
    }
    auto C = [&](int i, double def) -> double { return i < (int) cfg.size() ? cfg[i] : def; };

    const int maxTok   = (int) C(C_MAXTOK, 256);
    const float temp   = (float) C(C_TEMP, 0.7);
    const int topK     = (int) C(C_TOPK, 40);
    const float topP   = (float) C(C_TOPP, 0.9);
    const float minP   = (float) C(C_MINP, 0.05);
    const float repPen = (float) C(C_REP, 1.08);
    const int repLastN = (int) C(C_REPLAST, 128);
    const uint32_t seed = C(C_SEED, -1) < 0 ? LLAMA_DEFAULT_SEED : (uint32_t) C(C_SEED, 0);
    const bool lookupOn = C(C_LOOKUP, 0) > 0.5 && temp <= 0.45f && s->box->attn_only;
    const int lookupN  = (int) C(C_LOOKUPN, 8);

    std::vector<std::string> stopList;
    if (stops) {
        jsize sn = env->GetArrayLength(stops);
        for (jsize i = 0; i < sn; ++i) {
            auto js = (jstring) env->GetObjectArrayElement(stops, i);
            const char * c = env->GetStringUTFChars(js, nullptr);
            if (c && *c) { stopList.emplace_back(c); }
            env->ReleaseStringUTFChars(js, c);
            env->DeleteLocalRef(js);
        }
    }

    llama_sampler_chain_params sp = llama_sampler_chain_default_params();
    sp.no_perf = true;
    llama_sampler * chain = llama_sampler_chain_init(sp);
    if (repPen > 1.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(
                llama_vocab_n_tokens(s->box->vocab), repLastN, repPen, 0.0f, 0.0f));
    }
    if (grammar) {
        const char * g = env->GetStringUTFChars(grammar, nullptr);
        llama_sampler * gs = llama_sampler_init_grammar(s->box->vocab, g, "root");
        env->ReleaseStringUTFChars(grammar, g);
        if (!gs) {
            llama_sampler_free(chain);
            env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid output grammar"); return;
        }
        llama_sampler_chain_add(chain, gs);
    }
    if (topK > 0) llama_sampler_chain_add(chain, llama_sampler_init_top_k(topK));
    if (topP > 0.0f && topP < 1.0f) llama_sampler_chain_add(chain, llama_sampler_init_top_p(topP, 1));
    if (minP > 0.0f) llama_sampler_chain_add(chain, llama_sampler_init_min_p(minP, 1));
    llama_sampler_chain_add(chain, llama_sampler_init_temp(std::max(0.01f, temp)));
    llama_sampler_chain_add(chain, llama_sampler_init_dist(seed));

    JniSink sink;
    if (!sink.bind(env, sinkObj)) {
        // 宁可明确失败，也不要把「跑完了但一个 token 都没回调」伪装成成功
        llama_sampler_free(chain);
        jclass ex = env->FindClass("java/lang/IllegalStateException");
        if (ex) env->ThrowNew(ex, "TokenSink 回调签名不匹配（native 与 Kotlin 声明不一致）");
        return;
    }

    // ── 阶段 1：前缀缓存对齐 ─────────────────────────────
    jsize pn = promptIds ? env->GetArrayLength(promptIds) : 0;
    std::vector<llama_token> prompt((size_t) std::max(0, (int) pn));
    if (pn > 0) env->GetIntArrayRegion(promptIds, 0, pn, reinterpret_cast<jint *>(prompt.data()));

    if (pn <= 0 || maxTok < 1 || (int64_t)pn + maxTok + 2 > s->n_ctx) {
        llama_sampler_free(chain);
        sink.done({0,0,(double)pn,0,0},REASON_ERROR); return;
    }
    int cached = 0;
    if (!prompt.empty()) {
        size_t common = 0, lim = std::min(prompt.size(), s->hist.size());
        while (common < lim && prompt[common] == s->hist[common]) ++common;
        cached = (int) std::min(common, prompt.size()-1); // refresh final logits

        if (!s->box->attn_only && cached < (int) s->hist.size()) {
            // 混合/循环结构（部分 KV 无法按区间移除）只允许「纯追加」复用；
            // 一旦前缀分叉就整体重置，宁可多算一次也不能让状态错位。
            llama_memory_clear(llama_get_memory(s->ctx), true);
            s->hist.clear();
            s->n_past = 0;
            cached = 0;
        } else if (cached < (int) s->hist.size()) {
            if (!llama_memory_seq_rm(llama_get_memory(s->ctx), s->seq, cached, -1)) { llama_memory_clear(llama_get_memory(s->ctx), true); cached=0; }
            s->hist.resize((size_t) cached);
            s->n_past = (llama_pos) cached;
        }
    }

    int64_t tPrefill0 = llama_time_us();
    int rc = 0;
    if (cached < (int) prompt.size()) {
        int need = (int) prompt.size() - cached;
        rc = evalTokens(s, prompt.data() + cached, need, true);
    }
    const double prefillMs = (llama_time_us() - tPrefill0) / 1000.0;
    const int promptTokens = (int) prompt.size();

    if (rc != 0) {
        llama_sampler_free(chain);
        std::vector<double> st = {prefillMs, 0, (double) promptTokens, 0, (double) cached};
        sink.done(st, rc == 2 ? REASON_CANCEL : REASON_ERROR);
        return;
    }

    // ── 阶段 2：解码循环 ────────────────────────────────
    sink.phase(1, "decoding");
    const int64_t tDec0 = llama_time_us();
    std::string raw; // only bytes not yet emitted
    int nGen = 0;
    int reason = REASON_MAX;
    auto flushBytes = [&](bool force) -> int {
        size_t n = force ? raw.size() : wire::releasePrefix(raw, wire::possibleStopSuffix(raw, stopList));
        if (n == 0) return 0;
        bool keep = sink.piece(raw.substr(0,n)); raw.erase(0,n);
        return keep ? 0 : 1;
    };
    auto appendPiece = [&](llama_token t) -> int {
        raw += pieceText(s->box->vocab,t);
        size_t cut = std::string::npos;
        for (const auto &st : stopList) cut = std::min(cut,raw.find(st));
        if (cut != std::string::npos) { raw.resize(cut); flushBytes(true); return 2; }
        return flushBytes(false);
    };

    llama_token pending = LLAMA_TOKEN_NULL;
    bool needDecode = false;

    while (nGen < maxTok) {
        if (s->cancel.load()) { reason = REASON_CANCEL; break; }
        if (s->n_past + 2 >= s->n_ctx) { reason = REASON_MAX; break; }

        // 取下一个待解码 token
        if (!needDecode) {
            llama_token t = llama_sampler_sample(chain, s->ctx, -1);
            if (llama_vocab_is_eog(s->box->vocab, t)) { reason = REASON_EOG; break; }
            pending = t;
            needDecode = true;
        }

        // 投机路径：一次 decode 校验 [pending + 草稿]
        bool didLookup = false;
        if (lookupOn) {
            std::vector<llama_token> tmp = s->hist;
            tmp.push_back(pending);
            std::vector<llama_token> drafts;
            const int room = std::min(lookupN, std::min(maxTok - nGen - 1, (int) (s->n_ctx - s->n_past - 4)));
            proposeDrafts(tmp, room, drafts);

            if (!drafts.empty()) {
                didLookup = true;
                llama_batch_ext_clear(s->batch);
                const llama_pos p0 = s->n_past;
                int i0 = llama_batch_ext_add_token(s->batch, s->seq, pending);
                llama_pos pp = p0;
                llama_batch_ext_set_pos(s->batch, i0, &pp);
                llama_batch_ext_set_output_logits(s->batch, i0, true);
                for (int i = 0; i < (int) drafts.size(); ++i) {
                    int idx = llama_batch_ext_add_token(s->batch, s->seq, drafts[i]);
                    llama_pos p = p0 + 1 + i;
                    llama_batch_ext_set_pos(s->batch, idx, &p);
                    llama_batch_ext_set_output_logits(s->batch, idx, true);
                }
                if (llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch) != 0) {
                    reason = REASON_ERROR;
                    break;
                }

                int accepted = 0;
                llama_token verdict = LLAMA_TOKEN_NULL;
                for (int i = 0; i < (int) drafts.size(); ++i) {
                    llama_token c = llama_sampler_sample(chain, s->ctx, i);
                    if (c != drafts[i]) { verdict = c; break; }
                    accepted = i + 1;
                }
                if (verdict == LLAMA_TOKEN_NULL) {
                    verdict = llama_sampler_sample(chain, s->ctx, (int) drafts.size());
                }

                // 发出本次确认的 token
                int st = appendPiece(pending);
                nGen++;
                for (int i = 0; st == 0 && i < accepted && nGen < maxTok; ++i) {
                    st = appendPiece(drafts[i]);
                    nGen++;
                    if (st != 0) break;
                }
                // 回滚未被接受的草稿 KV（hist 必须与 KV 严格同步，否则下一轮前缀比对会错位）
                s->hist.push_back(pending);
                for (int i = 0; i < accepted; ++i) s->hist.push_back(drafts[i]);
                s->n_past = p0 + 1 + accepted;
                if (accepted < (int) drafts.size()) {
                    llama_memory_seq_rm(llama_get_memory(s->ctx), s->seq, s->n_past, -1);
                }

                if (st == 1) { reason = REASON_CANCEL; break; }
                if (st == 2) { reason = REASON_STOP; break; }
                if (llama_vocab_is_eog(s->box->vocab, verdict)) { reason = REASON_EOG; break; }

                pending = verdict;
                needDecode = true;
                continue;
            }
        }

        // 常规路径：单 token decode
        if (!didLookup) {
            int st = appendPiece(pending);
            nGen++;
            if (st == 1) { reason = REASON_CANCEL; break; }
            if (st == 2) { reason = REASON_STOP; break; }

            llama_batch_ext_clear(s->batch);
            int idx = llama_batch_ext_add_token(s->batch, s->seq, pending);
            llama_pos p = s->n_past;
            llama_batch_ext_set_pos(s->batch, idx, &p);
            llama_batch_ext_set_output_logits(s->batch, idx, true);
            if (llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch) != 0) {
                reason = REASON_ERROR;
                break;
            }
            s->hist.push_back(pending);
            s->n_past += 1;
            needDecode = false;
            pending = LLAMA_TOKEN_NULL;
        }
    }

    flushBytes(true);
    const double decodeMs = (llama_time_us() - tDec0) / 1000.0;
    llama_sampler_free(chain);

    std::vector<double> stats = {prefillMs, decodeMs, (double) promptTokens, (double) nGen, (double) cached};
    sink.done(stats, reason);
    LOGI("gen: prompt=%d cached=%d gen=%d prefill=%.0fms decode=%.0fms reason=%d",
         promptTokens, cached, nGen, prefillMs, decodeMs, reason);
}

JNIEXPORT jboolean JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeSaveState(JNIEnv * env, jobject, jlong h, jstring path) {
    auto * s = asSession(h);
    if (!s) return JNI_FALSE;
    std::lock_guard<std::mutex> lk(s->mu);
    const char * p = env->GetStringUTFChars(path, nullptr);
    if (s->hist.size() > 2048 || llama_state_seq_get_size(s->ctx,s->seq) > 64ULL*1024*1024-16384) { env->ReleaseStringUTFChars(path,p); return JNI_FALSE; }
    size_t n = llama_state_seq_save_file(s->ctx, p, s->seq, s->hist.data(), s->hist.size());
    env->ReleaseStringUTFChars(path, p);
    return n > 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_mipulse_ai_engine_LlamaBridge_nativeLoadState(JNIEnv * env, jobject, jlong h, jstring path) {
    auto * s = asSession(h);
    if (!s) return JNI_FALSE;
    std::lock_guard<std::mutex> lk(s->mu);
    const char * p = env->GetStringUTFChars(path, nullptr);
    std::vector<llama_token> toks((size_t) s->n_ctx, 0);
    size_t nOut = 0;
    size_t n = llama_state_seq_load_file(s->ctx, p, s->seq, toks.data(), toks.size(), &nOut);
    env->ReleaseStringUTFChars(path, p);
    if (n == 0) return JNI_FALSE;
    toks.resize(nOut);
    s->hist = toks;
    s->n_past = (llama_pos) toks.size();
    return JNI_TRUE;
}

} // extern "C"
