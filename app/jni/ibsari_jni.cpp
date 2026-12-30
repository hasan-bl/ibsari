// JNI wrapper for إبصاري: llama.cpp + mtmd, with an explicit Hexagon (HTP) probe.
#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <map>
#include <mutex>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <cstdarg>
#include <dlfcn.h>
#include <dirent.h>
#include <errno.h>
#include <sys/stat.h>
#include <chrono>

#include "ggml.h"
#include "ggml-backend.h"
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

// Hexagon (HTP) probe. 0 = off: the app starts on CPU with no device scan and no delay.
// The code below is kept intact on purpose, see docs/hexagon-findings.md for why it is off.
#ifndef IBSARI_HEX_PROBE
#define IBSARI_HEX_PROBE 0
#endif

#define TAG "IBSARI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static llama_model   * g_model     = nullptr;
static llama_context * g_ctx       = nullptr;
static mtmd_context  * g_mctx      = nullptr;   // CPU vision
static mtmd_context  * g_mctx_hex  = nullptr;   // HTP vision, if it came up
static ggml_backend_dev_t g_hex_dev = nullptr;
static int             g_threads   = 4;
static char            g_stats[256]      = {0};
static char            g_stats_hex[256]  = {0};
static char            g_init_stats[256] = {0};
static char            g_backend[32]     = "cpu";

// ---------- native log capture: unique lines only, repeats counted ----------

static std::mutex                g_log_mu;
static std::vector<std::string>  g_uniq;
static std::vector<int>          g_uniq_count;
static std::map<std::string,int> g_uniq_idx;

static void buf_line(const std::string & line) {
    std::lock_guard<std::mutex> lk(g_log_mu);
    auto it = g_uniq_idx.find(line);
    if (it != g_uniq_idx.end()) {
        g_uniq_count[it->second]++;
        return;
    }
    if (g_uniq.size() >= 120) return;
    g_uniq_idx[line] = (int) g_uniq.size();
    g_uniq.push_back(line);
    g_uniq_count.push_back(1);
}

static void buf_linef(const char * fmt, ...) {
    char tmp[600];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(tmp, sizeof(tmp), fmt, ap);
    va_end(ap);
    buf_line(std::string(tmp));
}

static void buf_text(const char * text) {
    if (!text) return;
    const char * p = text;
    while (*p) {
        const char * e = strchr(p, '\n');
        std::string line = e ? std::string(p, (size_t)(e - p)) : std::string(p);
        while (!line.empty() && (line.back() == ' ' || line.back() == '\r' || line.back() == '\t')) {
            line.pop_back();
        }
        if (!line.empty()) buf_line(line);
        if (!e) break;
        p = e + 1;
    }
}

static bool interesting(const char * t) {
    static const char * skip[] = {
        "load_tensors:", "assigned to device", "set_abort_callback", "print_info:",
        "done_getting_tensors",
    };
    for (const char * k : skip) {
        if (strstr(t, k)) return false;
    }
    static const char * keys[] = {
        "hex", "HTP", "fail", "error", "unsup", "throw", "backend",
        "ADSP", "skel", "session", "dsp", "DSP", "offload", "dev[",
    };
    for (const char * k : keys) {
        if (strcasestr(t, k)) return true;
    }
    return false;
}

static void native_log_cb(enum ggml_log_level level, const char * text, void *) {
    if (!text) return;
    int prio = (level == GGML_LOG_LEVEL_ERROR) ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO;
    __android_log_write(prio, "IBSARI-NATIVE", text);
    if (interesting(text)) buf_text(text);
}

static double now_ms() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

static std::string jstr(JNIEnv * env, jstring s) {
    if (!s) return std::string();
    const char * c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

// ---------- describe on a given mtmd context ----------

static std::string describe_with(mtmd_context * mctx, const unsigned char * data, size_t len,
                                 int maxTokens, char * stats, size_t stats_sz) {
    if (!mctx || !g_ctx) return std::string();

    double t0 = now_ms();
    mtmd_helper_init_opt opt = mtmd_helper_init_opt_default();
    mtmd_helper_bitmap_wrapper w = mtmd_helper_bitmap_init_from_buf(mctx, data, len, false, opt);
    if (!w.bitmap) {
        LOGE("bitmap decode failed, bytes=%zu", len);
        buf_linef("bitmap decode failed bytes=%zu", len);
        return std::string();
    }
    double t1 = now_ms();

    const char * marker = mtmd_get_marker(mctx);
    std::string prompt;
    prompt += "<|im_start|>system\n";
    prompt += "أنت تصف ما أمام المستخدم الكفيف بإيجاز شديد بالعربية الفصحى، جملة واحدة قصيرة، بلا مقدمات.";
    prompt += "<|im_end|>\n<|im_start|>user\n";
    prompt += marker;
    prompt += "\nصف ما في الصورة.";
    prompt += "<|im_end|>\n<|im_start|>assistant\n";

    mtmd_input_text txt;
    txt.text          = prompt.c_str();
    txt.text_len      = prompt.size();
    txt.add_special   = true;
    txt.parse_special = true;

    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    const mtmd_bitmap * bm = w.bitmap;
    int32_t rc = mtmd_tokenize(mctx, chunks, &txt, &bm, 1);
    if (rc != 0) {
        LOGE("mtmd_tokenize rc=%d", rc);
        buf_linef("mtmd_tokenize failed rc=%d", rc);
        mtmd_input_chunks_free(chunks);
        mtmd_bitmap_free(w.bitmap);
        return std::string();
    }

    // What the model actually received, and how many image tokens it became. Measured, per frame.
    uint32_t inx = mtmd_bitmap_get_nx(bm);
    uint32_t iny = mtmd_bitmap_get_ny(bm);
    int itok = 0;
    for (size_t ci = 0; ci < mtmd_input_chunks_size(chunks); ci++) {
        const mtmd_input_chunk * ch = mtmd_input_chunks_get(chunks, ci);
        if (ch && mtmd_input_chunk_get_type(ch) == MTMD_INPUT_CHUNK_TYPE_IMAGE) {
            itok += (int) mtmd_input_chunk_get_n_tokens(ch);
        }
    }
    buf_linef("img=%ux%u tokens=%d", inx, iny, itok);

    llama_memory_clear(llama_get_memory(g_ctx), true);
    llama_pos n_past = 0;
    rc = mtmd_helper_eval_chunks(mctx, g_ctx, chunks, n_past, 0, (int32_t) 512, true, &n_past);
    if (rc != 0) {
        LOGE("eval_chunks rc=%d", rc);
        buf_linef("eval_chunks failed rc=%d", rc);
        mtmd_input_chunks_free(chunks);
        mtmd_bitmap_free(w.bitmap);
        return std::string();
    }
    double t2 = now_ms();

    llama_sampler * smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    const llama_vocab * vocab = llama_model_get_vocab(g_model);

    std::string out;
    int ntok = 0;
    for (int i = 0; i < maxTokens; i++) {
        llama_token id = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, id)) break;
        char piece[512];
        int np = llama_token_to_piece(vocab, id, piece, (int32_t) sizeof(piece), 0, true);
        if (np > 0) out.append(piece, (size_t) np);
        ntok++;
        if (ntok >= 8 && (out.find('.') != std::string::npos || out.find('\n') != std::string::npos ||
                          out.find("\xD8\x9F") != std::string::npos || out.find('!') != std::string::npos)) break;
        llama_batch batch = llama_batch_get_one(&id, 1);
        if (llama_decode(g_ctx, batch) != 0) break;
    }
    double t3 = now_ms();

    if (stats && stats_sz) {
        snprintf(stats, stats_sz, "enc=%.0f pre=%.0f gen=%.0f tok=%d img=%ux%u tokens=%d",
                 t1 - t0, t2 - t1, t3 - t2, ntok, inx, iny, itok);
    }
    llama_sampler_free(smpl);
    mtmd_input_chunks_free(chunks);
    mtmd_bitmap_free(w.bitmap);
    return out;
}

// ---------- JNI ----------

extern "C" JNIEXPORT jint JNICALL
Java_com_hasanbelal_ibsari_MainActivity_nativeInit(JNIEnv * env, jclass, jstring modelPath,
                                                   jstring mmprojPath, jint threads, jstring libDir) {
    if (g_ctx) return 0;
    g_threads = threads > 0 ? threads : 4;
    std::string mp = jstr(env, modelPath);
    std::string pp = jstr(env, mmprojPath);
    std::string ld = jstr(env, libDir);

    ggml_log_set(native_log_cb, nullptr);
    llama_log_set(native_log_cb, nullptr);
    mtmd_helper_log_set(native_log_cb, nullptr);

    llama_backend_init();

    if (!ld.empty()) {
        setenv("ADSP_LIBRARY_PATH", ld.c_str(), 1);
        buf_linef("env ADSP_LIBRARY_PATH=%s", ld.c_str());
    }

    // 1. CPU and plugins next to us. The default scan fails inside an app process, so use the
    //    explicit directory (this is what made 0.1.4 work).
    if (!ld.empty()) ggml_backend_load_all_from_path(ld.c_str());
    if (ggml_backend_dev_count() == 0) ggml_backend_load_all();
    buf_linef("after cpu load devs=%zu", ggml_backend_dev_count());

    auto log_devs = [&](const char * tag) {
        size_t n = ggml_backend_dev_count();
        buf_linef("%s devs=%zu", tag, n);
        for (size_t i = 0; i < n; i++) {
            ggml_backend_dev_t d = ggml_backend_dev_get(i);
            const char * nm = ggml_backend_dev_name(d);
            const char * ds = ggml_backend_dev_description(d);
            buf_linef("%s dev[%zu]=%s (%s)", tag, i, nm ? nm : "?", ds ? ds : "?");
            if (!g_hex_dev && nm && strstr(nm, "HTP")) g_hex_dev = d;
        }
    };
    log_devs("cpu");

    if (ggml_backend_dev_count() > 0) {
        const char * nm = ggml_backend_dev_name(ggml_backend_dev_get(0));
        if (nm && nm[0]) snprintf(g_backend, sizeof(g_backend), "%s", nm);
    }

    // ---- Hexagon probe: disabled at build time (IBSARI_HEX_PROBE 0) ----
#if IBSARI_HEX_PROBE
    // 1b. The HTP driver loads libcdsprpc.so by name, and an app's linker namespace does not
    //     search /vendor/lib64, so that dlopen fails with "not found". Try the absolute paths the
    //     system uses, log every result, and keep the first handle open with RTLD_GLOBAL so the
    //     later by-name dlopen inside libggml-hexagon.so can find it already loaded.
    if (!ld.empty()) {
        static void * g_rpc_handle = nullptr;
        const char * rpc_paths[] = {
            "/vendor/lib64/libcdsprpc.so",
            "/vendor/lib64/hw/libcdsprpc.so",
            "/system/lib64/libcdsprpc.so",
            "/vendor/lib/libcdsprpc.so",
            nullptr
        };
        for (int i = 0; rpc_paths[i]; i++) {
            struct stat rs;
            if (stat(rpc_paths[i], &rs) == 0) {
                buf_linef("rpc stat %s ok size=%ld", rpc_paths[i], (long) rs.st_size);
            } else {
                buf_linef("rpc stat %s fail errno=%d", rpc_paths[i], errno);
            }
            void * rh = dlopen(rpc_paths[i], RTLD_NOW | RTLD_GLOBAL);
            if (rh) {
                buf_linef("rpc dlopen %s OK", rpc_paths[i]);
                if (!g_rpc_handle) g_rpc_handle = rh;
            } else {
                const char * e = dlerror();
                buf_linef("rpc dlopen %s fail: %s", rpc_paths[i], e ? e : "?");
            }
        }
        DIR * vd = opendir("/vendor/lib64");
        if (!vd) {
            buf_linef("vendor lib64 opendir fail errno=%d", errno);
        } else {
            int n = 0, m = 0;
            struct dirent * de;
            while ((de = readdir(vd))) {
                n++;
                if (strstr(de->d_name, "rpc")) { m++; buf_linef("vendor lib64 entry %s", de->d_name); }
            }
            closedir(vd);
            buf_linef("vendor lib64 entries=%d rpc_matches=%d", n, m);
        }
        void * nb = dlopen("libcdsprpc.so", RTLD_NOW | RTLD_GLOBAL);
        if (nb) {
            buf_linef("rpc by-name dlopen OK");
        } else {
            const char * e = dlerror();
            buf_linef("rpc by-name dlopen fail: %s", e ? e : "?");
        }
    }

    // 2. Hexagon is not a dl plugin: the release .so exports ggml_backend_hexagon_reg but not
    //    ggml_backend_init, so the loader rejects it. Call its reg function ourselves and register
    //    the result. htpdrv_init() returns an error code instead of throwing, so this is safe.
    if (!g_hex_dev && !ld.empty()) {
        std::string hexpath = ld + "/libggml-hexagon.so";
        struct stat st;
        if (stat(hexpath.c_str(), &st) == 0) {
            buf_linef("hex file %s size=%ld", hexpath.c_str(), (long) st.st_size);
        } else {
            buf_linef("hex file missing at %s (errno=%d)", hexpath.c_str(), errno);
        }
        void * h = dlopen(hexpath.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!h) {
            const char * e = dlerror();
            buf_linef("hex dlopen failed: %s", e ? e : "?");
        } else {
            buf_linef("hex dlopen ok");
            typedef ggml_backend_reg_t (*hex_reg_fn)(void);
            hex_reg_fn fn = (hex_reg_fn) dlsym(h, "ggml_backend_hexagon_reg");
            if (!fn) {
                const char * e = dlerror();
                buf_linef("hex symbol ggml_backend_hexagon_reg missing: %s", e ? e : "?");
            } else {
                ggml_backend_reg_t reg = nullptr;
                try {
                    reg = fn();
                } catch (const std::exception & ex) {
                    buf_linef("hex reg threw: %s", ex.what());
                } catch (...) {
                    buf_linef("hex reg threw unknown");
                }
                if (!reg) {
                    buf_linef("hex reg returned NULL (htpdrv_init failed)");
                } else {
                    ggml_backend_register(reg);
                    buf_linef("hex reg registered: %s", ggml_backend_reg_name(reg));
                }
            }
        }
        log_devs("hex");
    }

    if (g_hex_dev) {
        buf_linef("hex device found: %s", ggml_backend_dev_name(g_hex_dev));
        double th0 = now_ms();
        ggml_backend_t hb = nullptr;
        try {
            hb = ggml_backend_dev_init(g_hex_dev, nullptr);
        } catch (const std::exception & e) {
            buf_linef("hex init threw: %s", e.what());
        } catch (...) {
            buf_linef("hex init threw unknown");
        }
        if (hb) {
            buf_linef("hex init ok in %.0f ms", now_ms() - th0);
            ggml_backend_free(hb);
        } else {
            buf_linef("hex init returned null in %.0f ms", now_ms() - th0);
        }
    } else {
        buf_linef("hex not registered, skipping session probe");
    }

#else
    buf_linef("hex probe disabled at build time, starting on CPU");
#endif

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;

    double t0 = now_ms();
    g_model = llama_model_load_from_file(mp.c_str(), mparams);
    if (!g_model) { LOGE("model load failed: %s", mp.c_str()); buf_linef("model load failed"); return -1; }
    double model_ms = now_ms() - t0;

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx           = 1024;
    cparams.n_batch         = 512;
    cparams.n_ubatch        = 512;
    cparams.n_threads       = g_threads;
    cparams.n_threads_batch = g_threads;

    g_ctx = llama_init_from_model(g_model, cparams);
    if (!g_ctx) { LOGE("context init failed"); buf_linef("context init failed"); return -2; }

    mtmd_context_params mcp = mtmd_context_params_default();
    mcp.use_gpu       = false;
    mcp.print_timings = true;
    mcp.n_threads     = g_threads;
    mcp.warmup        = true;

    t0 = now_ms();
    g_mctx = mtmd_init_from_file(pp.c_str(), g_model, mcp);
    if (!g_mctx) { LOGE("mmproj init failed: %s", pp.c_str()); buf_linef("mmproj init failed"); return -3; }
    double mtmd_ms = now_ms() - t0;
    if (!mtmd_support_vision(g_mctx)) return -4;

    if (g_hex_dev) {
        double th = now_ms();
        mtmd_context_params mcp2 = mcp;
        mcp2.use_gpu = true;
        mcp2.device  = g_hex_dev;
        mcp2.warmup  = false;
        try {
            g_mctx_hex = mtmd_init_from_file(pp.c_str(), g_model, mcp2);
        } catch (const std::exception & e) {
            buf_linef("hex mtmd threw: %s", e.what());
        } catch (...) {
            buf_linef("hex mtmd threw unknown");
        }
        buf_linef("hex mtmd %s in %.0f ms", g_mctx_hex ? "ok" : "failed", now_ms() - th);
    }

    snprintf(g_init_stats, sizeof(g_init_stats), "model_ms=%.0f mtmd_ms=%.0f be=%s hex=%d",
             model_ms, mtmd_ms, g_backend, g_mctx_hex ? 1 : 0);
    buf_linef("engine ready %s", g_init_stats);
    return 0;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_hasanbelal_ibsari_MainActivity_nativeDescribe(JNIEnv * env, jclass, jbyteArray jpeg, jint maxTokens) {
    if (!g_ctx || !g_mctx || !jpeg) return env->NewStringUTF("");
    jsize n = env->GetArrayLength(jpeg);
    std::vector<unsigned char> buf((size_t) n);
    env->GetByteArrayRegion(jpeg, 0, n, reinterpret_cast<jbyte *>(buf.data()));
    std::string out = describe_with(g_mctx, buf.data(), buf.size(), maxTokens, g_stats, sizeof(g_stats));
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_hasanbelal_ibsari_MainActivity_nativeDescribeHex(JNIEnv * env, jclass, jbyteArray jpeg, jint maxTokens) {
    if (!g_ctx || !g_mctx_hex || !jpeg) return env->NewStringUTF("");
    jsize n = env->GetArrayLength(jpeg);
    std::vector<unsigned char> buf((size_t) n);
    env->GetByteArrayRegion(jpeg, 0, n, reinterpret_cast<jbyte *>(buf.data()));
    std::string out = describe_with(g_mctx_hex, buf.data(), buf.size(), maxTokens, g_stats_hex, sizeof(g_stats_hex));
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_hasanbelal_ibsari_MainActivity_nativeHexAvailable(JNIEnv *, jclass) {
    return g_mctx_hex ? 1 : 0;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_hasanbelal_ibsari_MainActivity_nativeHexStats(JNIEnv * env, jclass) {
    return env->NewStringUTF(g_stats_hex);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_hasanbelal_ibsari_MainActivity_nativeDrainLog(JNIEnv * env, jclass) {
    std::string out;
    {
        std::lock_guard<std::mutex> lk(g_log_mu);
        for (size_t i = 0; i < g_uniq.size(); i++) {
            if (i) out += "\n";
            out += g_uniq[i];
            if (g_uniq_count[i] > 1) {
                char suf[16];
                snprintf(suf, sizeof(suf), " (x%d)", g_uniq_count[i]);
                out += suf;
            }
        }
        g_uniq.clear();
        g_uniq_count.clear();
        g_uniq_idx.clear();
    }
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_hasanbelal_ibsari_MainActivity_nativeLastStats(JNIEnv * env, jclass) {
    return env->NewStringUTF(g_stats);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_hasanbelal_ibsari_MainActivity_nativeInitStats(JNIEnv * env, jclass) {
    return env->NewStringUTF(g_init_stats);
}

extern "C" JNIEXPORT void JNICALL
Java_com_hasanbelal_ibsari_MainActivity_nativeShutdown(JNIEnv *, jclass) {
    if (g_mctx_hex) { mtmd_free(g_mctx_hex); g_mctx_hex = nullptr; }
    if (g_mctx) { mtmd_free(g_mctx); g_mctx = nullptr; }
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
    llama_backend_free();
}
