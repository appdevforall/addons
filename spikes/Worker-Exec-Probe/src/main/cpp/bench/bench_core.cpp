#include "bench_core.h"

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <mutex>
#include <vector>

#include <dirent.h>
#include <sched.h>
#include <sys/resource.h>
#include <unistd.h>
#include <cerrno>

#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "llama.h"

int64_t bench_now_ns() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

std::string bench_affinity() {
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof set, &set) != 0) return "?";
    std::string out;
    const int n = (int) sysconf(_SC_NPROCESSORS_CONF);
    for (int i = 0; i < n; i++) {
        if (!CPU_ISSET(i, &set)) continue;
        int j = i;
        while (j + 1 < n && CPU_ISSET(j + 1, &set)) j++;
        if (!out.empty()) out += ",";
        out += std::to_string(i);
        if (j > i) out += "-" + std::to_string(j);
        i = j;
    }
    return out;
}

int bench_reset_affinity() {
    cpu_set_t set;
    CPU_ZERO(&set);
    const int n = (int) sysconf(_SC_NPROCESSORS_CONF);
    for (int i = 0; i < n; i++) CPU_SET(i, &set);
    return sched_setaffinity(0, sizeof set, &set) == 0 ? 0 : errno;
}

static double ms_since(int64_t t0) { return (bench_now_ns() - t0) / 1e6; }

// Same list and order as AI-Agent-Local's llama-android.cpp (CPU_VARIANTS).
static const char *const CPU_VARIANTS[] = {
    "android_armv8.6_1.so",
    "android_armv8.2_2.so",
    "android_armv8.2_1.so",
    "android_armv8.0_1.so",
};

static bool env_is_1(const char *name) {
    const char *v = getenv(name);
    return v && strcmp(v, "1") == 0;
}

std::string bench_load_backend() {
    static std::once_flag once;
    static std::string loaded;
    std::call_once(once, [] {
        // Spike 5: the same variants built with GGML_OPENMP=OFF ship under another file name.
        const std::string prefix = env_is_1("COGO_NO_OPENMP") ? "libggml-cpu-noomp-" : "libggml-cpu-";
        for (const char *variant : CPU_VARIANTS) {
            const std::string v = prefix + variant;
            if (ggml_backend_load(v.c_str()) != nullptr) {
                loaded = v;
                break;
            }
        }
        llama_backend_init();
    });
    return loaded;
}

static ggml_backend_reg_t cpu_reg() {
    return ggml_backend_dev_backend_reg(ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU));
}

// Whether the loaded CPU backend says it was built with OpenMP: checks the mode is what it claims.
static bool backend_has_openmp() {
    auto get = (ggml_backend_get_features_t) ggml_backend_reg_get_proc_address(cpu_reg(), "ggml_backend_get_features");
    if (!get) return false;
    for (ggml_backend_feature *f = get(cpu_reg()); f && f->name; f++) {
        if (strcmp(f->name, "OPENMP") == 0) return true;
    }
    return false;
}

// Whole-process CPU time in ms and context switches. Unlike /proc/self/task, this includes threads
// that have exited, which is every ggml thread when no threadpool is attached.
static void process_usage(double *cpu_ms, long *vol, long *invol) {
    rusage u{};
    getrusage(RUSAGE_SELF, &u);
    *cpu_ms = (u.ru_utime.tv_sec + u.ru_stime.tv_sec) * 1e3 + (u.ru_utime.tv_usec + u.ru_stime.tv_usec) / 1e3;
    *vol = u.ru_nvcsw;
    *invol = u.ru_nivcsw;
}

// VmHWM (peak resident set) of this process, in kB, or -1.
static long vm_hwm_kb() {
    FILE *f = fopen("/proc/self/status", "re");
    if (!f) return -1;
    char line[256];
    long kb = -1;
    while (fgets(line, sizeof line, f)) {
        if (sscanf(line, "VmHWM: %ld kB", &kb) == 1) break;
    }
    fclose(f);
    return kb;
}

// Context switches summed over this process's threads named `comm` (all threads when null):
// voluntary (the thread blocked or slept) and involuntary (it was preempted).
static void ctx_switches(const char *comm, long *vol, long *invol) {
    *vol = *invol = 0;
    DIR *d = opendir("/proc/self/task");
    if (!d) return;
    while (dirent *e = readdir(d)) {
        if (e->d_name[0] == '.') continue;
        char path[96], name[64] = {0};
        if (comm) {
            snprintf(path, sizeof path, "/proc/self/task/%s/comm", e->d_name);
            FILE *f = fopen(path, "re");
            if (!f) continue;
            if (fgets(name, sizeof name, f)) name[strcspn(name, "\n")] = 0;
            fclose(f);
            if (strcmp(name, comm) != 0) continue;
        }
        snprintf(path, sizeof path, "/proc/self/task/%s/status", e->d_name);
        FILE *f = fopen(path, "re");
        if (!f) continue;
        char line[128];
        long v;
        while (fgets(line, sizeof line, f)) {
            if (sscanf(line, "voluntary_ctxt_switches: %ld", &v) == 1) *vol += v;
            else if (sscanf(line, "nonvoluntary_ctxt_switches: %ld", &v) == 1) *invol += v;
        }
        fclose(f);
    }
    closedir(d);
}

// FNV-1a of the generated text: equal hashes mean both paths produced the same output.
static uint64_t fnv1a(const std::string &s) {
    uint64_t h = 1469598103934665603ULL;
    for (unsigned char c : s) {
        h ^= c;
        h *= 1099511628211ULL;
    }
    return h;
}

static std::string error_json(const char *what) {
    return std::string("{\"ok\":false,\"error\":\"") + what + "\"}";
}

std::string bench_run(const BenchParams &p, TokenSink sink, void *user) {
    const std::string affinity = bench_affinity();
    const std::string variant = bench_load_backend();
    if (variant.empty()) return error_json("no CPU backend variant loaded");

    const int64_t t_start = bench_now_ns();
    llama_model_params mp = llama_model_default_params();
    llama_model *model = llama_model_load_from_file(p.model_path, mp);
    if (!model) return error_json("llama_model_load_from_file failed");
    const double load_ms = ms_since(t_start);

    int n_threads = p.n_threads;
    if (n_threads <= 0) n_threads = std::max(1, std::min(8, (int) sysconf(_SC_NPROCESSORS_ONLN) - 2));

    const int64_t t_ctx = bench_now_ns();
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) p.n_ctx;
    cp.n_batch = (uint32_t) p.n_ctx;
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;
    cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;  // as AI-Agent-Local
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        llama_model_free(model);
        return error_json("llama_init_from_model failed");
    }
    // Without OpenMP and without this, ggml starts and joins its threads for every graph.
    ggml_threadpool_t pool = nullptr;
    if (env_is_1("COGO_THREADPOOL")) {
        auto pool_new = (decltype(ggml_threadpool_new) *) ggml_backend_reg_get_proc_address(cpu_reg(), "ggml_threadpool_new");
        ggml_threadpool_params tpp = ggml_threadpool_params_default(n_threads);
        pool = pool_new ? pool_new(&tpp) : nullptr;
        if (!pool) {
            llama_free(ctx);
            llama_model_free(model);
            return error_json("threadpool create failed");
        }
        llama_attach_threadpool(ctx, pool, nullptr);
    }
    // The context must go first: it still points at the pool.
    auto release = [&] {
        llama_free(ctx);
        if (pool) {
            auto pool_free = (decltype(ggml_threadpool_free) *) ggml_backend_reg_get_proc_address(cpu_reg(), "ggml_threadpool_free");
            if (pool_free) pool_free(pool);
        }
        llama_model_free(model);
    };
    const double ctx_ms = ms_since(t_ctx);

    const llama_vocab *vocab = llama_model_get_vocab(model);
    const int plen = (int) strlen(p.prompt);
    std::vector<llama_token> toks(plen + 8);
    int n_prompt = llama_tokenize(vocab, p.prompt, plen, toks.data(), (int) toks.size(), true, true);
    if (n_prompt < 0) {
        toks.resize(-n_prompt);
        n_prompt = llama_tokenize(vocab, p.prompt, plen, toks.data(), (int) toks.size(), true, true);
    }
    toks.resize(std::max(n_prompt, 0));

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

    const int64_t t_prompt = bench_now_ns();
    if (llama_decode(ctx, llama_batch_get_one(toks.data(), (int32_t) toks.size())) != 0) {
        llama_sampler_free(smpl);
        release();
        return error_json("prompt decode failed");
    }
    const double prompt_ms = ms_since(t_prompt);

    std::string text;
    double first_token_ms = -1, sink_ms = 0;
    int n_gen = 0;
    // In the IDE the llama threads share the process with everything else, so count only
    // threads named like the bench thread (ggml's OpenMP threads inherit its name).
    char self_comm[64] = {0};
    {
        FILE *f = fopen("/proc/thread-self/comm", "re");
        if (f) {
            if (fgets(self_comm, sizeof self_comm, f)) self_comm[strcspn(self_comm, "\n")] = 0;
            fclose(f);
        }
    }
    long vol0, invol0;
    ctx_switches(self_comm[0] ? self_comm : nullptr, &vol0, &invol0);
    double cpu0, cpu1;
    long pvol0, pinvol0, pvol1, pinvol1;
    process_usage(&cpu0, &pvol0, &pinvol0);
    const int64_t t_gen = bench_now_ns();
    char piece[256];
    for (; n_gen < p.n_predict; n_gen++) {
        llama_token tok = llama_sampler_sample(smpl, ctx, -1);
        if (llama_vocab_is_eog(vocab, tok)) break;
        int n = llama_token_to_piece(vocab, tok, piece, sizeof piece, 0, true);
        if (n < 0) n = 0;
        text.append(piece, (size_t) n);
        const int64_t t_tok = bench_now_ns();
        if (first_token_ms < 0) first_token_ms = (t_tok - t_prompt) / 1e6;
        if (sink) {
            sink(user, piece, (size_t) n, t_tok);
            sink_ms += ms_since(t_tok);
        }
        if (llama_decode(ctx, llama_batch_get_one(&tok, 1)) != 0) break;
    }
    const double gen_ms = ms_since(t_gen);
    process_usage(&cpu1, &pvol1, &pinvol1);
    long vol1, invol1;
    ctx_switches(self_comm[0] ? self_comm : nullptr, &vol1, &invol1);
    const long hwm = vm_hwm_kb();
    const double total_ms = ms_since(t_start);

    // CPU time the process burns while the loaded model sits idle, as a resident worker does
    // between requests.
    const char *idle_env = getenv("COGO_IDLE_MS");
    const int idle_ms = idle_env ? atoi(idle_env) : 0;
    double idle_cpu_ms = 0;
    if (idle_ms > 0) {
        double c0, c1;
        long v, i;
        process_usage(&c0, &v, &i);
        usleep((useconds_t) idle_ms * 1000);
        process_usage(&c1, &v, &i);
        idle_cpu_ms = c1 - c0;
    }

    llama_sampler_free(smpl);
    release();

    char buf[1536];
    snprintf(buf, sizeof buf,
             "{\"ok\":true,\"variant\":\"%s\",\"threads\":%d,\"load_ms\":%.1f,\"ctx_ms\":%.1f,"
             "\"prompt_tokens\":%d,\"prompt_ms\":%.1f,\"first_token_ms\":%.1f,\"gen_tokens\":%d,"
             "\"gen_ms\":%.1f,\"tok_per_s\":%.2f,\"sink_ms\":%.2f,\"total_ms\":%.1f,"
             "\"vm_hwm_kb\":%ld,\"text_hash\":\"%016llx\",\"affinity\":\"%s\",\"affinity_after\":\"%s\",\"gen_vcsw\":%ld,\"gen_nvcsw\":%ld,"
             "\"openmp\":%s,\"pool\":%s,\"gen_cpu_ms\":%.0f,\"proc_vcsw\":%ld,\"proc_nvcsw\":%ld,"
             "\"idle_ms\":%d,\"idle_cpu_ms\":%.1f}",
             variant.c_str(), n_threads, load_ms, ctx_ms, (int) toks.size(), prompt_ms,
             first_token_ms, n_gen, gen_ms, n_gen > 0 ? n_gen / (gen_ms / 1000.0) : 0.0, sink_ms,
             total_ms, hwm, (unsigned long long) fnv1a(text), affinity.c_str(),
             bench_affinity().c_str(), vol1 - vol0, invol1 - invol0,
             backend_has_openmp() ? "true" : "false", pool ? "true" : "false", cpu1 - cpu0,
             pvol1 - pvol0, pinvol1 - pinvol0, idle_ms, idle_cpu_ms);
    return buf;
}
