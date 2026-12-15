// 本地翻译：用 llama.cpp 在手机 CPU 上跑翻译模型（StreamRevise）。
//
// 只有一个模型、一个上下文，所有调用都在同一个翻译线程上（LocalTranslator），这里不加锁。
// 上一次的提示和输出留在 KV 缓存里：新提示和上一次开头相同的部分不再重算，
// “正在说”逐字变长时大约能省一半的计算。
#include <jni.h>
#include <atomic>
#include <chrono>
#include <string>
#include <vector>
#include "llama.h"
#include "ggml-backend.h"

namespace {
llama_model *g_model = nullptr;
llama_context *g_ctx = nullptr;
const llama_vocab *g_vocab = nullptr;
llama_sampler *g_smpl = nullptr;
std::vector<llama_token> g_cached;
std::atomic<bool> g_abort{false};
bool g_backends_loaded = false;

double nowMs() {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

bool abortCallback(void *) { return g_abort.load(); }

void freeAll() {
    if (g_smpl) llama_sampler_free(g_smpl);
    if (g_ctx) llama_free(g_ctx);
    if (g_model) llama_model_free(g_model);
    g_smpl = nullptr;
    g_ctx = nullptr;
    g_model = nullptr;
    g_vocab = nullptr;
    g_cached.clear();
}

std::string str(JNIEnv *env, jstring s) {
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

/** 字符串转成 Java 的 UTF-16。模型可能输出不完整的 UTF-8（一个字被拆在两个片段之间），NewStringUTF 遇到会崩溃。 */
jstring toJava(JNIEnv *env, const std::string &s) {
    std::u16string out;
    size_t i = 0;
    while (i < s.size()) {
        unsigned char c = s[i];
        uint32_t cp;
        int len;
        if (c < 0x80) { cp = c; len = 1; }
        else if ((c >> 5) == 6) { cp = c & 0x1F; len = 2; }
        else if ((c >> 4) == 14) { cp = c & 0x0F; len = 3; }
        else if ((c >> 3) == 30) { cp = c & 0x07; len = 4; }
        else { i++; continue; }
        if (i + len > s.size()) break;
        bool ok = true;
        for (int k = 1; k < len; k++) {
            unsigned char cc = s[i + k];
            if ((cc >> 6) != 2) { ok = false; break; }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (!ok) { i++; continue; }
        i += len;
        if (cp >= 0x10000) {
            cp -= 0x10000;
            out.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
        } else {
            out.push_back(static_cast<char16_t>(cp));
        }
    }
    return env->NewString(reinterpret_cast<const jchar *>(out.data()), static_cast<jsize>(out.size()));
}
}  // namespace

/** 加载模型。成功返回空字符串，失败返回原因。libDir：放各个 CPU 版本计算库的目录（App 的 nativeLibraryDir）。 */
extern "C" JNIEXPORT jstring JNICALL
Java_app_livesub_LlamaNative_load(JNIEnv *env, jobject, jstring libDir, jstring path, jint threads, jint nCtx) {
    freeAll();
    if (!g_backends_loaded) {
        // 按手机 CPU 支持的指令挑最快的一个计算库
        ggml_backend_load_all_from_path(str(env, libDir).c_str());
        llama_backend_init();
        g_backends_loaded = true;
    }
    if (ggml_backend_dev_count() == 0) return env->NewStringUTF("这台手机的处理器不支持本地翻译");
    auto mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(str(env, path).c_str(), mp);
    if (!g_model) return env->NewStringUTF("翻译模型加载失败（文件可能损坏）");
    auto cp = llama_context_default_params();
    cp.n_ctx = nCtx;
    cp.n_batch = 512;
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    cp.abort_callback = abortCallback;
    cp.abort_callback_data = nullptr;
    g_ctx = llama_init_from_model(g_model, cp);
    if (!g_ctx) {
        freeAll();
        return env->NewStringUTF("翻译模型内存不够");
    }
    g_vocab = llama_model_get_vocab(g_model);
    g_smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(g_smpl, llama_sampler_init_greedy());
    return env->NewStringUTF("");
}

/** 当前用的是哪个计算库（日志用）。 */
extern "C" JNIEXPORT jstring JNICALL
Java_app_livesub_LlamaNative_backend(JNIEnv *env, jobject) {
    std::string r;
    for (size_t i = 0; i < ggml_backend_reg_count(); i++) {
        if (!r.empty()) r += ", ";
        r += ggml_backend_reg_name(ggml_backend_reg_get(i));
    }
    return env->NewStringUTF(r.c_str());
}

/**
 * 让正在进行（或马上要开始）的 generate 尽快结束（任何线程都可以调用）。
 * 标志一直保留到翻译线程调用 clearAbort：generate 开始时不自动清除，
 * 否则在“取出任务”和“进入 generate”之间来的中止会被清掉，整次翻译照样跑完。
 */
extern "C" JNIEXPORT void JNICALL
Java_app_livesub_LlamaNative_abort(JNIEnv *, jobject) { g_abort = true; }

extern "C" JNIEXPORT void JNICALL
Java_app_livesub_LlamaNative_clearAbort(JNIEnv *, jobject) { g_abort = false; }

/**
 * 翻译一次。prompt 是已经套好对话格式的完整文本（含特殊记号）。
 * 返回各项用 \u0001 隔开：输出文字、提示记号数、实际重算的记号数、读提示毫秒、生成记号数、生成毫秒、是否被中止(0/1)。
 * 出错时返回以 "!" 开头的原因。
 */
extern "C" JNIEXPORT jstring JNICALL
Java_app_livesub_LlamaNative_generate(JNIEnv *env, jobject, jstring jprompt, jint maxTokens) {
    if (!g_ctx) return env->NewStringUTF("!模型没有加载");
    if (g_abort) return env->NewStringUTF("!中止");
    std::string prompt = str(env, jprompt);
    int n = -llama_tokenize(g_vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, false, true);
    if (n <= 0) return env->NewStringUTF("!提示为空");
    std::vector<llama_token> toks(n);
    llama_tokenize(g_vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), toks.data(), n, false, true);
    if (n + maxTokens > static_cast<int>(llama_n_ctx(g_ctx))) return env->NewStringUTF("!这段文字太长");

    auto mem = llama_get_memory(g_ctx);
    size_t keep = 0;
    while (keep < g_cached.size() && keep < toks.size() && g_cached[keep] == toks[keep]) keep++;
    if (keep == toks.size()) keep--;  // 至少重算最后一个记号，才有下一个字的概率
    if (keep == 0) {
        llama_memory_clear(mem, true);
    } else if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(keep), -1)) {
        llama_memory_clear(mem, true);
        keep = 0;
    }
    g_cached.assign(toks.begin(), toks.begin() + static_cast<long>(keep));

    double t0 = nowMs();
    for (size_t i = keep; i < toks.size(); i += 512) {
        int cnt = static_cast<int>(std::min<size_t>(512, toks.size() - i));
        int rc = llama_decode(g_ctx, llama_batch_get_one(toks.data() + i, cnt));
        if (rc != 0) {
            // 中止或出错：缓存里的内容不可靠了，下次从头算
            llama_memory_clear(mem, true);
            g_cached.clear();
            return env->NewStringUTF(g_abort ? "!中止" : "!计算出错");
        }
    }
    g_cached.insert(g_cached.end(), toks.begin() + static_cast<long>(keep), toks.end());
    double t1 = nowMs();

    std::string out;
    int gen = 0;
    bool aborted = false;
    llama_sampler_reset(g_smpl);
    for (; gen < maxTokens; gen++) {
        if (g_abort) { aborted = true; break; }
        llama_token t = llama_sampler_sample(g_smpl, g_ctx, -1);
        if (llama_vocab_is_eog(g_vocab, t)) break;
        char buf[256];
        int len = llama_token_to_piece(g_vocab, t, buf, sizeof(buf), 0, false);
        if (len > 0) out.append(buf, static_cast<size_t>(len));
        if (llama_decode(g_ctx, llama_batch_get_one(&t, 1)) != 0) { aborted = true; break; }
        g_cached.push_back(t);
    }
    if (aborted) {
        llama_memory_clear(mem, true);
        g_cached.clear();
    }
    double t2 = nowMs();
    std::string meta = "\x01" + std::to_string(toks.size()) + "\x01" + std::to_string(toks.size() - keep) + "\x01" +
                       std::to_string(static_cast<long>(t1 - t0)) + "\x01" + std::to_string(gen) + "\x01" +
                       std::to_string(static_cast<long>(t2 - t1)) + "\x01" + (aborted ? "1" : "0");
    return toJava(env, out + meta);
}

extern "C" JNIEXPORT void JNICALL
Java_app_livesub_LlamaNative_free(JNIEnv *, jobject) { freeAll(); }
