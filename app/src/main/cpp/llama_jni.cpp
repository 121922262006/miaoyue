// llama_jni.cpp — com.dsh.comic.llm.LlamaCppNative 的 native 实现。
//
// 设计原则（与 Java 侧契约一一对应）：
// - 所有入口都拿全局互斥锁：llama_context 非线程安全，Kotlin 侧 prepare/translate
//   虽然各自有锁，但这里再兜一层，native 崩溃没有任何回旋余地。
// - 任何失败路径返回 false/null，**绝不抛 JNI 异常、绝不崩溃** ——
//   上层 Kotlin 拿到失败就走在线降级（彩云 → gtx），用户无感。
// - 输出用 UTF-8 → UTF-16 手工转换后 NewString：NewStringUTF 吃不下
//   4 字节 UTF-8（emoji/扩展汉字），模型译文里出现就崩，不能赌。

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define LOG_TAG "llama_jni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

struct State {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    int n_ctx = 0;
    // 最近一次 complete 的统计（Kotlin 侧取走写到文件 —— 这台 EMUI 真机
    // 把应用 logcat 全吞了，文件是唯一可观测通道）
    char last_stats[1024] = {0};
};

State g_state;
std::mutex g_mutex;

std::string to_str(JNIEnv * env, jstring js) {
    if (!js) return {};
    const char * p = env->GetStringUTFChars(js, nullptr);
    std::string s = p ? p : "";
    if (p) env->ReleaseStringUTFChars(js, p);
    return s;
}

/**
 * 按 **UTF-8 字符边界**截断到最多 maxBytes 字节。
 *
 * 为什么不能用 printf 的 `%.120s`：那是**按字节**截，中文一个字 3 字节，
 * 切在第 120 字节上会切进汉字中间，产生非法 UTF-8。之后
 * `env->NewStringUTF()` 遇到非法序列直接 `abort()`（不是抛异常，是进程级 abort）：
 *
 *     JNI DETECTED ERROR IN APPLICATION: input is not valid Modified UTF-8:
 *     illegal continuation byte 0
 *
 * 2026-10-20 真机实测踩中：chars=144、head 是中文，截断点正好落在汉字中间，
 * 翻译完成后整个进程 SIGABRT —— 而且**之前几次没崩纯属碰巧对齐**，是个定时炸弹。
 *
 * UTF-8 续字节形如 10xxxxxx，遇到就往回退一个字节，直到落在字符起始位置。
 */
std::string utf8_truncate(const std::string & s, size_t maxBytes) {
    if (s.size() <= maxBytes) return s;
    size_t n = maxBytes;
    while (n > 0 && (static_cast<unsigned char>(s[n]) & 0xC0) == 0x80) --n;
    return s.substr(0, n);
}

jstring to_jstring(JNIEnv * env, const std::string & utf8) {
    // UTF-8 -> UTF-16（含代理对）。非法字节按 U+FFFD 跳过，不崩。
    std::vector<jchar> out;
    out.reserve(utf8.size());
    size_t i = 0;
    const size_t n = utf8.size();
    while (i < n) {
        const unsigned char c = (unsigned char) utf8[i];
        uint32_t cp = 0;
        size_t len = 0;
        if (c < 0x80) { cp = c; len = 1; }
        else if ((c & 0xE0) == 0xC0) { cp = c & 0x1F; len = 2; }
        else if ((c & 0xF0) == 0xE0) { cp = c & 0x0F; len = 3; }
        else if ((c & 0xF8) == 0xF0) { cp = c & 0x07; len = 4; }
        else { ++i; continue; }
        if (i + len > n) { ++i; continue; }
        bool ok = true;
        for (size_t k = 1; k < len; ++k) {
            const unsigned char cc = (unsigned char) utf8[i + k];
            if ((cc & 0xC0) != 0x80) { ok = false; break; }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (!ok || (len == 2 && cp < 0x80) || (len == 3 && cp < 0x800) ||
            (len == 4 && cp < 0x10000) || cp > 0x10FFFF) { i += len; continue; }
        if (cp >= 0xD800 && cp <= 0xDFFF) { i += len; continue; }  // 半个代理对，丢弃
        i += len;
        if (cp < 0x10000) {
            out.push_back((jchar) cp);
        } else {
            cp -= 0x10000;
            out.push_back((jchar) (0xD800 + (cp >> 10)));
            out.push_back((jchar) (0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(out.data(), (jsize) out.size());
}

// 用模型自带的 chat template 把 system/user 包成完整 prompt。
// 失败时退化为裸拼接：小模板库没覆盖的模型至少还能跑（质量差一点好过没有）。
bool format_prompt(const std::string & system, const std::string & user, std::string & out) {
    const char * tmpl = llama_model_chat_template(g_state.model, nullptr);
    if (tmpl && *tmpl) {
        std::vector<llama_chat_message> msgs = {
            {"system", system.c_str()},
            {"user",   user.c_str()},
        };
        std::vector<char> buf(2 * (system.size() + user.size()) + 2048, 0);
        int32_t n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true,
                                              buf.data(), (int32_t) buf.size());
        if (n > (int32_t) buf.size()) {          // 预估不够，按返回值扩一次
            buf.resize((size_t) n + 1, 0);
            n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true,
                                          buf.data(), (int32_t) buf.size());
        }
        if (n > 0) {
            out.assign(buf.data(), std::min((size_t) n, std::strlen(buf.data())));
            return true;
        }
        LOGW("chat_apply_template failed, fallback to raw concat");
    }
    out = system + "\n\n" + user;
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_dsh_comic_llm_LlamaCppNative_load(JNIEnv * env, jobject, jstring jPath,
                                           jint contextSize, jint threads) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_state.model && g_state.ctx) return JNI_TRUE;   // 幂等

    const std::string path = to_str(env, jPath);
    if (path.empty()) return JNI_FALSE;

    llama_backend_init();

    auto mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;          // 纯 CPU：不编译 GPU 后端，包体省 20MB+
    // **不用 mmap**（2026-10-19 真机实测结论，别改回去）
    //
    // 历史：这里原本是 MMAP_MLOCK（mmap + mlock），注释写着"不锁的话首次推理
    // 要按页故障换入 1.1GB，实测 6~10 分钟"。那是在 Mate9SE 上 mlock 能成功
    // 的前提下成立的。换到 7.6GB 的 JLN-AL00（EMUI 12）后 mlock 被拒
    // （llama-mmap.cpp 只打一条 WARN 就继续），于是退化成**纯 mmap**：
    // 模型 1.1GB 的页落在 page cache 里，系统内存一紧就被内核优先回收。
    //
    // 实测症状（可复现）：推理中 RES 从 1.5GB 掉到 247MB，4 个推理线程仍
    // 满频 2.2GHz、100% CPU，但 17 分钟跑不完一次 320 token 的推理。
    // 关键判据：VmSwap 只有 17MB（**不是 swap thrashing**），而 iow/sys 飙升
    // —— 每生成一个 token 都要从闪存重读整个模型。
    //
    // 改用 LLAMA_LOAD_MODE_MLOCK：use_mmap=false，模型 read 进**匿名内存**，
    // 再尝试 mlock。匿名内存的回收优先级低于 page cache，即使 mlock 仍被拒，
    // 也不会被当成"随时可丢的缓存"清掉。代价：加载时一次性吃掉 1.1GB，
    // 需要设备有余量（加载前用户得清一清后台）。
    mparams.load_mode = LLAMA_LOAD_MODE_MLOCK;
    llama_model * model = llama_model_load_from_file(path.c_str(), mparams);
    if (!model) {
        LOGW("model load failed: %s", path.c_str());
        return JNI_FALSE;
    }

    auto cparams = llama_context_default_params();
    cparams.n_ctx           = (uint32_t) std::max(512, (int) contextSize);
    cparams.n_threads       = std::max(1, (int) threads);
    cparams.n_threads_batch = std::max(1, (int) threads);
    llama_context * ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        LOGW("context init failed");
        llama_model_free(model);
        return JNI_FALSE;
    }

    g_state.model  = model;
    g_state.ctx    = ctx;
    g_state.n_ctx  = (int) cparams.n_ctx;
    LOGI("model loaded: %s ctx=%d threads=%d", path.c_str(), g_state.n_ctx, threads);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_dsh_comic_llm_LlamaCppNative_complete(JNIEnv * env, jobject, jstring jSystem,
                                               jstring jUser, jint maxTokens, jboolean sakura) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_state.model || !g_state.ctx) return nullptr;

    const std::string system = to_str(env, jSystem);
    const std::string user   = to_str(env, jUser);
    if (user.empty()) return nullptr;

    std::string prompt;
    format_prompt(system, user, prompt);

    const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
    if (!vocab) return nullptr;

    // 掩码后的对白 prompt 一般几百 token；预分配一次，不够再扩。
    std::vector<llama_token> tokens(prompt.size() + 16);
    int32_t n_tok = llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(),
                                   tokens.data(), (int32_t) tokens.size(),
                                   /* add_special */ false, /* parse_special */ true);
    if (n_tok < 0) {
        tokens.resize((size_t) (-n_tok));
        n_tok = llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(),
                               tokens.data(), (int32_t) tokens.size(),
                               false, true);
    }
    if (n_tok <= 0) {
        LOGW("tokenize failed");
        return nullptr;
    }
    if (n_tok + 32 >= g_state.n_ctx) {
        LOGW("prompt too long: %d tokens, ctx=%d", n_tok, g_state.n_ctx);
        return nullptr;
    }

    // 计时起点必须在这里 —— 之前 t0 取在 prompt eval **之后**，把最慢的那一段
    // 整段吞掉了：真机实测 ms 报 89.6s，实际调用耗时约 1000s，差的 910s
    // 全在 prompt eval（56 字符的 prompt ≈ 40 token，折合 22 秒/token）。
    // 不修这个，任何"推理只花 90 秒"的判断都是假的。
    const int64_t t_all = ggml_time_ms();

    // 每次翻译都是独立对话：先清 KV cache，位置从 0 重新数。
    llama_memory_clear(llama_get_memory(g_state.ctx), true);

    auto batch = llama_batch_get_one(tokens.data(), n_tok);
    if (llama_decode(g_state.ctx, batch) != 0) {
        LOGW("prompt decode failed");
        return nullptr;
    }
    const int64_t t_prefill_done = ggml_time_ms();

    auto sparams = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    // 翻译要稳定：低温 + 截断采样。贪心（greedy）在长译文上容易复读，
    // 0.2 的温度实测在「稳定」和「不死板」之间比较平衡。
    //
    // ★ Sakura 系模型用官方推荐参数：temperature 0.1 / top_p 0.3 /
    //   repetition penalty 1（= 关闭），退化时再加 frequency_penalty 0.1~0.2。
    //   官方 README 明确：不按它的推荐参数不保证与说明一致的质量。
    //   通用模型（Qwen2.5 等）保持原来的 0.2 / 0.95 不动。
    const bool isSakura = sakura == JNI_TRUE;
    const float temp = isSakura ? 0.1f : 0.2f;
    const float topP = isSakura ? 0.3f : 0.95f;
    if (isSakura) {
        // frequency_penalty 0.1：防长译文退化（官方建议值 0.1~0.2 取保守端）；
        // repeat 1.0 = 关闭（官方推荐值就是 1）
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(
            (int32_t) llama_vocab_n_tokens(vocab), 64, 1.0f, 0.1f, 0.0f));
    }
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(topP, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    const llama_token eos = llama_vocab_eos(vocab);
    std::string out;
    llama_token tok = 0;
    bool hit_eog = false;
    int32_t n_gen = 0;   // 实际生成的 token 数（历史 bug：上报的是 maxTokens 上限）
    const int64_t t0 = ggml_time_ms();
    for (int32_t i = 0; i < maxTokens; ++i) {
        tok = llama_sampler_sample(smpl, g_state.ctx, -1);
        llama_sampler_accept(smpl, tok);
        if (tok == eos || llama_vocab_is_eog(vocab, tok)) { hit_eog = true; break; }

        char piece[256];
        int32_t np = llama_token_to_piece(vocab, tok, piece, sizeof(piece), 0, false);
        if (np > 0) { out.append(piece, (size_t) np); ++n_gen; }

        auto one = llama_batch_get_one(&tok, 1);
        const int32_t rc = llama_decode(g_state.ctx, one);
        if (rc != 0) { LOGW("decode token %d failed rc=%d", i, rc); break; }
    }
    llama_sampler_free(smpl);

    // 常见尾巴清理：某些模型 EOS 前会吐模板残余。
    while (!out.empty() && (out.back() == '\n' || out.back() == '\r' || out.back() == ' ')) out.pop_back();

    const int64_t t_end = ggml_time_ms();
    const long long gen_ms     = (long long) (t_end - t0);
    const long long prefill_ms = (long long) (t_prefill_done - t_all);
    const double tok_s = gen_ms > 0 ? n_gen * 1000.0 / (double) gen_ms : 0.0;
    // head 必须按 UTF-8 字符边界截断（见 utf8_truncate 的注释）：
    // 直接用 %.120s 会切进汉字中间，后续 NewStringUTF 直接 abort 整个进程。
    const std::string head = utf8_truncate(out, 120);
    snprintf(g_state.last_stats, sizeof(g_state.last_stats),
             "tokens=%d limit=%d eog=%d prompt_tok=%d prefill_ms=%lld gen_ms=%lld ms=%lld "
             "chars=%zu tok_per_s=%.2f head=%s",
             n_gen, maxTokens, hit_eog ? 1 : 0, n_tok,
             prefill_ms, gen_ms, (long long) (t_end - t_all),
             out.size(), tok_s, head.c_str());
    LOGI("complete: %s", g_state.last_stats);

    if (out.empty()) return nullptr;

    return to_jstring(env, out);
}

JNIEXPORT jstring JNICALL
Java_com_dsh_comic_llm_LlamaCppNative_lastStats(JNIEnv * env, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    // 不能用 NewStringUTF：它要求严格的 Modified UTF-8，遇到非法序列是
    // **进程级 abort**（不是抛异常），整个 app 直接没。to_jstring 会跳过非法字节。
    // 正常路径下 last_stats 已经是干净的（head 在写入前就按字符边界截过），
    // 这里只是兜底 —— 万一将来又有人往里塞裸字节。
    return to_jstring(env, std::string(g_state.last_stats));
}

JNIEXPORT void JNICALL
Java_com_dsh_comic_llm_LlamaCppNative_free(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_state.ctx) { llama_free(g_state.ctx); g_state.ctx = nullptr; }
    if (g_state.model) { llama_model_free(g_state.model); g_state.model = nullptr; }
    g_state.n_ctx = 0;
}

}  // extern "C"
