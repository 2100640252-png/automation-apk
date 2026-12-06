#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>
#include <unistd.h>
#include <vector>

#include "llama.h"
#include "ggml-backend.h"

#define LOG_TAG "MasterLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

llama_model *g_model = nullptr;
std::mutex g_mutex;
std::atomic<bool> g_cancel{false};
std::string g_last_error;

void set_error(const std::string &message) {
    g_last_error = message;
    LOGE("%s", message.c_str());
}

void log_callback(ggml_log_level level, const char *text, void *) {
    if (text == nullptr) return;
    const int priority = (level == GGML_LOG_LEVEL_ERROR) ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO;
    __android_log_write(priority, LOG_TAG, text);
}

std::string jstring_to_string(JNIEnv *env, jstring value) {
    if (value == nullptr) return "";
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string result = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(value, chars);
    return result;
}

std::string trim_incomplete_utf8(const std::string &input) {
    size_t end = input.size();
    size_t i = end;
    int continuation = 0;
    while (i > 0) {
        --i;
        const unsigned char c = static_cast<unsigned char>(input[i]);
        if ((c & 0x80) == 0) {
            return input.substr(0, end);
        }
        if ((c & 0xC0) == 0x80) {
            continuation++;
            if (continuation > 3) break;
            continue;
        }
        int expected = 0;
        if ((c & 0xE0) == 0xC0) expected = 1;
        else if ((c & 0xF0) == 0xE0) expected = 2;
        else if ((c & 0xF8) == 0xF0) expected = 3;
        else break;
        if (continuation >= expected) return input.substr(0, end);
        return input.substr(0, i);
    }
    return input.substr(0, end);
}

void free_model_locked() {
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_automation_work_LlamaEngine_nativeInit(JNIEnv *env, jobject, jstring nativeLibDir) {
    std::lock_guard<std::mutex> lock(g_mutex);
    llama_log_set(log_callback, nullptr);
    const std::string path = jstring_to_string(env, nativeLibDir);
    if (!path.empty()) {
        ggml_backend_load_all_from_path(path.c_str());
    } else {
        ggml_backend_load_all();
    }
    llama_backend_init();
    const size_t reg_count = ggml_backend_reg_count();
    const size_t dev_count = ggml_backend_dev_count();
    LOGI("llama backend initialized, nativeLibDir=%s reg=%zu dev=%zu",
         path.c_str(), reg_count, dev_count);
    if (reg_count == 0 || dev_count == 0) {
        set_error("ggml 后端未加载：nativeLibDir 下无后端库（期望 libggml-cpu*.so，实际后端注册数=" +
                  std::to_string(reg_count) + " 设备数=" + std::to_string(dev_count) +
                  "，下一步：检查 APK 的 lib/arm64-v8a 后端库是否完整）");
        return 1;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_automation_work_LlamaEngine_nativeLoad(JNIEnv *env, jobject, jstring modelPath) {
    std::lock_guard<std::mutex> lock(g_mutex);
    const std::string path = jstring_to_string(env, modelPath);
    free_model_locked();
    llama_model_params params = llama_model_default_params();
    params.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(path.c_str(), params);
    if (g_model == nullptr) {
        set_error("llama_model_load_from_file 返回空：" + path);
        return 1;
    }
    LOGI("model loaded: %s", path.c_str());
    return 0;
}

JNIEXPORT jstring JNICALL
Java_com_automation_work_LlamaEngine_nativeGenerate(
    JNIEnv *env, jobject, jstring promptText, jint maxTokens, jint timeoutMs) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_cancel.store(false);
    if (g_model == nullptr) {
        set_error("模型未加载");
        return nullptr;
    }
    const std::string prompt = jstring_to_string(env, promptText);
    const int predict = std::max(1, std::min<int>(maxTokens, 512));
    const auto deadline = std::chrono::steady_clock::now() +
        std::chrono::milliseconds(std::max(1000, timeoutMs));

    const llama_vocab *vocab = llama_model_get_vocab(g_model);
    const int n_prompt = -llama_tokenize(
        vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, true, true);
    if (n_prompt <= 0) {
        set_error("提示词分词失败");
        return nullptr;
    }
    std::vector<llama_token> prompt_tokens(static_cast<size_t>(n_prompt));
    if (llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                       prompt_tokens.data(), static_cast<int32_t>(prompt_tokens.size()),
                       true, true) < 0) {
        set_error("提示词分词失败");
        return nullptr;
    }

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = static_cast<uint32_t>(std::min(4096, std::max(1024, n_prompt + predict + 16)));
    ctx_params.n_batch = static_cast<uint32_t>(std::max(512, n_prompt));
    const int threads = std::max(2, std::min(4, static_cast<int>(sysconf(_SC_NPROCESSORS_ONLN)) - 2));
    ctx_params.n_threads = threads;
    ctx_params.n_threads_batch = threads;
    ctx_params.no_perf = true;

    llama_context *ctx = llama_init_from_model(g_model, ctx_params);
    if (ctx == nullptr) {
        set_error("llama_context 创建失败");
        return nullptr;
    }
    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler *sampler = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(sampler, llama_sampler_init_greedy());

    std::string output;
    llama_token next_token = 0;
    llama_batch batch = llama_batch_get_one(prompt_tokens.data(), static_cast<int32_t>(prompt_tokens.size()));
    int generated = 0;
    bool failed = false;
    while (generated < predict) {
        if (g_cancel.load()) {
            set_error("生成已取消");
            failed = true;
            break;
        }
        if (std::chrono::steady_clock::now() > deadline) {
            set_error("生成超时");
            failed = true;
            break;
        }
        if (llama_decode(ctx, batch) != 0) {
            set_error("llama_decode 失败");
            failed = true;
            break;
        }
        next_token = llama_sampler_sample(sampler, ctx, -1);
        if (llama_vocab_is_eog(vocab, next_token)) {
            break;
        }
        char buf[256];
        const int n = llama_token_to_piece(vocab, next_token, buf, sizeof(buf), 0, false);
        if (n < 0) {
            set_error("token 转文本失败");
            failed = true;
            break;
        }
        output.append(buf, static_cast<size_t>(n));
        batch = llama_batch_get_one(&next_token, 1);
        generated++;
    }

    llama_sampler_free(sampler);
    llama_free(ctx);

    if (failed) {
        return nullptr;
    }
    const std::string clean = trim_incomplete_utf8(output);
    return env->NewStringUTF(clean.c_str());
}

JNIEXPORT void JNICALL
Java_com_automation_work_LlamaEngine_nativeCancel(JNIEnv *, jobject) {
    g_cancel.store(true);
}

JNIEXPORT jstring JNICALL
Java_com_automation_work_LlamaEngine_nativeLastError(JNIEnv *env, jobject) {
    return env->NewStringUTF(g_last_error.c_str());
}

JNIEXPORT void JNICALL
Java_com_automation_work_LlamaEngine_nativeUnload(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    free_model_locked();
}

}  // extern "C"
