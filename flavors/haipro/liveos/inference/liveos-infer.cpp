// SPDX-License-Identifier: Apache-2.0
// Local, decoder-only text inference. One trusted conversation per process.
// No network, shell, tool execution, chat history, or automatic chat templating.
#include "llama.h"
#if defined(LIVEOS_DOTPROD)
#include <asm/hwcap.h>
#include <sys/auxv.h>
#endif
#include <nlohmann/json.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <limits>
#include <memory>
#include <string>
#include <vector>

using Json = nlohmann::json;
using Clock = std::chrono::steady_clock;
using Tokens = std::vector<llama_token>;
constexpr int BATCH = 512;
constexpr size_t MAX_REQUEST = 1024 * 1024;
constexpr size_t MAX_GRAMMAR = 64 * 1024;

struct Error { const char * code; };
static void require(bool ok, const char * code) { if (!ok) throw Error{code}; }
static int64_t elapsed(Clock::time_point from, Clock::time_point to = Clock::now()) {
    return std::chrono::duration_cast<std::chrono::milliseconds>(to - from).count();
}

struct Options {
    std::string model;
    int ctx = 8192;
    int threads = 4;
    int limit = 512;
    float temperature = 0;
    bool jsonl = false;
    std::vector<std::string> stop;
    std::string grammar;
};

// Bound memory even when a peer never sends a newline. Drain a bad request before replying.
static bool read_bounded(std::istream & in, bool line, size_t cap, std::string & text) {
    text.clear();
    bool oversize = false;
    char c;
    while (in.get(c)) {
        if (line && c == '\n') break;
        if (text.size() < cap) text.push_back(c);
        else oversize = true;
    }
    require(!oversize, "INPUT_TOO_LARGE");
    return !text.empty() || !in.eof();
}

static int bounded_int(const Json & value, int low, int high) {
    require(value.is_number_integer() && value >= low && value <= high, "INVALID_ARGUMENT");
    return value.get<int>();
}
static float temperature(const Json & value) {
    require(value.is_number() && value >= 0 && value <= 2, "INVALID_ARGUMENT");
    return value.get<float>();
}
static Options options(int argc, char ** argv) {
    Options o;
    for (int i = 1; i < argc; i++) {
        std::string opt = argv[i];
        if (opt == "--jsonl") { o.jsonl = true; continue; }
        require(i + 1 < argc, "INVALID_ARGUMENT");
        std::string arg = argv[++i];
        if (opt == "-m" || opt == "--model") o.model = arg;
        else if (opt == "-c" || opt == "--ctx-size") o.ctx = bounded_int(Json::parse(arg), 128, 65536);
        else if (opt == "-t" || opt == "--threads") o.threads = bounded_int(Json::parse(arg), 1, 32);
        else if (opt == "-n" || opt == "--n-predict") o.limit = bounded_int(Json::parse(arg), 1, 32768);
        else if (opt == "--temp") o.temperature = temperature(Json::parse(arg));
        else if (opt == "--stop") o.stop.push_back(arg);
        else if (opt == "--grammar-file") {
            std::ifstream file(arg);
            require(file && read_bounded(file, false, MAX_GRAMMAR, o.grammar), "INVALID_GRAMMAR");
        } else throw Error{"INVALID_ARGUMENT"};
    }
    require(!o.model.empty(), "MODEL_REQUIRED");
    return o;
}

struct Request {
    std::string prompt, grammar;
    std::vector<std::string> stop;
    int limit;
    float temp;
    bool reset = false;
    Request(const Options & o, const std::string & input)
        : grammar(o.grammar), stop(o.stop), limit(o.limit), temp(o.temperature) {
        if (!o.jsonl) prompt = input;
        else {
            Json obj = Json::parse(input);
            require(obj.is_object(), "INVALID_REQUEST");
            for (auto & item : obj.items()) {
                auto & key = item.key();
                auto & value = item.value();
                if (key == "prompt") prompt = value.get<std::string>();
                else if (key == "grammar") grammar = value.get<std::string>();
                else if (key == "stop") stop = value.get<std::vector<std::string>>();
                else if (key == "max_tokens") limit = bounded_int(value, 1, 32768);
                else if (key == "temperature") temp = temperature(value);
                else if (key == "reset") reset = value.get<bool>();
                else throw Error{"INVALID_ARGUMENT"};
            }
        }
        require(!prompt.empty(), "EMPTY_PROMPT");
        require(grammar.size() <= MAX_GRAMMAR && grammar.find('\0') == std::string::npos, "INVALID_GRAMMAR");
        require(stop.size() <= 16, "INVALID_STOP");
        for (const auto & s : stop) require(!s.empty() && s.size() <= 256, "INVALID_STOP");
    }
};

template<class T, void (*Free)(T *)>
using Owned = std::unique_ptr<T, decltype(Free)>;
using Sampler = Owned<llama_sampler, llama_sampler_free>;

class Worker {
    Owned<llama_model, llama_model_free> model{nullptr, llama_model_free};
    Owned<llama_context, llama_free> ctx{nullptr, llama_free};
    Owned<llama_batch_ext, llama_batch_ext_free> batch{nullptr, llama_batch_ext_free};
    const llama_vocab * vocab;
    llama_memory_t mem;
    Tokens cached;
    int window;

    Tokens tokenize(const std::string & prompt) const {
        // The caller has formatted ChatML. Recognize the model's actual special tokens.
        const int needed = llama_tokenize(vocab, prompt.data(), prompt.size(), nullptr, 0, true, true);
        require(needed < 0 && needed != std::numeric_limits<int>::min(), "TOKENIZATION_FAILED");
        require(-needed < window, "CONTEXT_LIMIT");
        Tokens tokens(-needed);
        require(llama_tokenize(vocab, prompt.data(), prompt.size(), tokens.data(), tokens.size(), true, true)
                        == -needed, "TOKENIZATION_FAILED");
        return tokens;
    }

    void append(const llama_token * t, int n, bool last) {
        llama_batch_ext_clear(batch.get());
        for (int i = 0; i < n; ++i) {
            int id = llama_batch_ext_add_token(batch.get(), 0, t[i]);
            llama_pos pos = static_cast<llama_pos>(cached.size()) + i;
            require(id >= 0 && llama_batch_ext_set_pos(batch.get(), id, &pos), "BATCH_FAILED");
        }
        if (last) llama_batch_ext_set_output_logits(batch.get(), n - 1, true);
        require(llama_process(ctx.get(), LLAMA_PROCESS_TYPE_DECODE, batch.get()) == 0, "DECODE_FAILED");
        cached.insert(cached.end(), t, t+n);
    }

    size_t prefill(const Tokens & tokens) {
        size_t common = 0;
        // Re-evaluate the final token on a complete hit to produce fresh logits.
        while (common < cached.size() && common + 1 < tokens.size() && tokens[common] == cached[common]) ++common;
        if (!common || !llama_memory_seq_rm(mem, 0, common, -1)) {
            llama_memory_clear(mem, false);
            common = 0;
        }
        cached.resize(common);
        while (cached.size() < tokens.size()) {
            auto n = std::min<size_t>(BATCH, tokens.size() - cached.size());
            append(tokens.data() + cached.size(), n, cached.size() + n == tokens.size());
        }
        return common;
    }

    Sampler make_sampler(const Request & r) const {
        Sampler s(llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
        require(s != nullptr, "SAMPLER_FAILED");
        if (!r.grammar.empty()) {
            auto * g = llama_sampler_init_grammar(vocab, r.grammar.c_str(), "root");
            require(g != nullptr, "INVALID_GRAMMAR");
            llama_sampler_chain_add(s.get(), g);
        }
        if (r.temp == 0) llama_sampler_chain_add(s.get(), llama_sampler_init_greedy());
        else {
            llama_sampler_chain_add(s.get(), llama_sampler_init_top_k(40));
            llama_sampler_chain_add(s.get(), llama_sampler_init_top_p(0.95f, 1));
            llama_sampler_chain_add(s.get(), llama_sampler_init_temp(r.temp));
            llama_sampler_chain_add(s.get(), llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
        }
        return s;
    }

public:
    explicit Worker(const Options & o) : window(o.ctx) {
        llama_model_params mp = llama_model_default_params();
        mp.n_gpu_layers = 0;
        model.reset(llama_model_load_from_file(o.model.c_str(), mp));
        require(model != nullptr, "MODEL_LOAD_FAILED");
        require(llama_model_has_decoder(model.get()) && !llama_model_has_encoder(model.get()), "UNSUPPORTED_MODEL");
        vocab = llama_model_get_vocab(model.get());
        auto cp = llama_context_default_params();
        cp.n_ctx = o.ctx;
        cp.n_batch = BATCH;
        cp.n_ubatch = 128;
        cp.n_threads = cp.n_threads_batch = o.threads;
        ctx.reset(llama_init_from_model(model.get(), cp));
        require(ctx != nullptr, "CONTEXT_INIT_FAILED");
        mem = llama_get_memory(ctx.get());
        batch.reset(llama_batch_ext_init(ctx.get()));
        require(mem && batch, "BATCH_FAILED");
        window = std::min<int>(window, llama_n_ctx(ctx.get()));
        cached.reserve(window);
    }

    void clear() {
        cached.clear();
        llama_memory_clear(mem, true);
    }

    Json generate(const Request & r) {
        const auto start = Clock::now();
        if (r.reset) clear();
        Tokens tokens = tokenize(r.prompt);
        auto s = make_sampler(r);
        size_t reused = prefill(tokens);
        const auto ready = Clock::now();
        std::string text;
        int count = 0;
        std::string reason = "length";
        int budget = std::min(r.limit, window - static_cast<int>(tokens.size()));
        while (count < budget) {
            llama_token id = llama_sampler_sample(s.get(), ctx.get(), -1);
            if (llama_vocab_is_eog(vocab, id)) { reason = "eog"; break; }
            char buf[1024];
            int n = llama_token_to_piece(vocab, id, buf, sizeof(buf), 0, true);
            require(n > 0, "TOKEN_PIECE_FAILED");
            size_t prior = text.size();
            text.append(buf, n);
            ++count;
            size_t at = std::string::npos;
            for (const auto & stop : r.stop) {
                size_t begin = prior >= stop.size() ? prior - stop.size() + 1 : 0;
                at = std::min(at, text.find(stop, begin));
            }
            if (at != std::string::npos) { text.resize(at); reason = "stop"; break; }
            if (count < budget) append(&id, 1, true);
        }
        const auto finish = Clock::now();
        return {{"ok",true},{"text",text},{"finish_reason",reason},{"prompt_tokens",tokens.size()},
                {"cached_tokens",reused},{"completion_tokens",count},{"prefill_ms",elapsed(start,ready)},
                {"decode_ms",elapsed(ready,finish)},{"elapsed_ms",elapsed(start,finish)}};
    }
};

static void quiet(ggml_log_level, const char *, void *) {}
int main(int argc, char ** argv) {
    // Model and grammar diagnostics can contain input. Return fixed codes only.
    if (!std::freopen("/dev/null", "w", stderr)) return 2;
    std::ios::sync_with_stdio(false);
    std::cin.tie(nullptr);
    llama_log_set(quiet, nullptr);
    try {
#if defined(LIVEOS_DOTPROD)
        constexpr unsigned long required = HWCAP_ASIMDDP | HWCAP_ASIMDHP | HWCAP_FPHP;
        require((getauxval(AT_HWCAP) & required) == required, "UNSUPPORTED_CPU");
#endif
        auto o = options(argc, argv);
        llama_backend_init();
        {
            Worker worker(o);
            while (true) {
                std::string input;
                Json result;
                try {
                    if (!read_bounded(std::cin, o.jsonl, MAX_REQUEST, input)) break;
                    result = worker.generate(Request(o, input));
                } catch (const Error & e) {
                    worker.clear();
                    result = {{"ok",false},{"error",e.code}};
                } catch (...) {
                    worker.clear();
                    result = {{"ok",false},{"error","INVALID_REQUEST"}};
                }
                if (o.jsonl) {
                    std::cout << result.dump(-1, ' ', false, Json::error_handler_t::replace) << '\n' << std::flush;
                    if (!std::cout) return 2;
                } else {
                    if (!result.at("ok").get<bool>()) return 1;
                    std::cout << result.at("text").get<std::string>() << std::flush;
                    break;
                }
            }
        }
        llama_backend_free();
        return 0;
    } catch (const Error & e) {
        std::cout << Json{{"ok",false},{"error",e.code}}.dump() << '\n' << std::flush;
    } catch (...) {
        std::cout << "{\"ok\":false,\"error\":\"INITIALIZATION_FAILED\"}\n" << std::flush;
    }
    return 1;
}
