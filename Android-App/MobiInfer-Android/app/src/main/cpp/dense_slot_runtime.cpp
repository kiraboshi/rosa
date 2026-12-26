#include "dense_slot_runtime.h"

#include "chat.h"
#include "common.h"
#include "ggml-backend.h"
#include "llama.h"
#include "logging.h"
#include "sampling.h"

#include <nlohmann/json.hpp>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <unordered_map>

namespace mobiinfer {

namespace {

static ggml_backend_dev_t g_aux_cpu_only_devices[1] = { nullptr };

static ggml_backend_dev_t find_aux_vulkan_device() {
    const size_t n = ggml_backend_dev_count();
    for (size_t i = 0; i < n; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (!dev) continue;
        if (ggml_backend_dev_type(dev) != GGML_BACKEND_DEVICE_TYPE_GPU &&
            ggml_backend_dev_type(dev) != GGML_BACKEND_DEVICE_TYPE_IGPU) {
            continue;
        }
        const char * name = ggml_backend_dev_name(dev);
        if (name && std::strncmp(name, "Vulkan", 6) == 0) {
            return dev;
        }
    }
    return nullptr;
}

static const char * aux_backend_name(AuxBackendMode mode) {
    switch (mode) {
        case AuxBackendMode::CPU_KLEIDIAI: return "CPU";
        case AuxBackendMode::VULKAN_GPU:   return "GPU_VULKAN";
        case AuxBackendMode::HTP_ARBITED:  return "NPU_HEXAGON";
    }
    return "CPU";
}

static int64_t file_size_bytes(const std::string & path) {
    FILE * f = std::fopen(path.c_str(), "rb");
    if (!f) return -1;
    std::fseek(f, 0, SEEK_END);
#if defined(_WIN32)
    const int64_t sz = (int64_t) _ftelli64(f);
#else
    const int64_t sz = (int64_t) ftello(f);
#endif
    std::fclose(f);
    return sz;
}

} // namespace

bool parse_kv_overrides_json(
        const std::string & json_str,
        std::vector<llama_model_kv_override> & out,
        std::string & err_out) {
    out.clear();
    if (json_str.empty()) {
        return true;
    }
    nlohmann::json doc;
    try {
        doc = nlohmann::json::parse(json_str);
    } catch (const std::exception & e) {
        err_out = std::string("Invalid kv_overrides JSON: ") + e.what();
        return false;
    }
    if (!doc.is_object()) {
        err_out = "kv_overrides JSON must be an object";
        return false;
    }
    for (const auto & item : doc.items()) {
        const std::string & key = item.key();
        if (key.empty() || key.size() >= sizeof(llama_model_kv_override::key)) {
            err_out = "Invalid kv_override key length: " + key;
            return false;
        }
        llama_model_kv_override ov{};
        std::strncpy(ov.key, key.c_str(), sizeof(ov.key) - 1);
        ov.key[sizeof(ov.key) - 1] = '\0';

        const auto & val = item.value();
        if (val.is_boolean()) {
            ov.tag = LLAMA_KV_OVERRIDE_TYPE_BOOL;
            ov.val_bool = val.get<bool>();
        } else if (val.is_number_integer()) {
            ov.tag = LLAMA_KV_OVERRIDE_TYPE_INT;
            ov.val_i64 = val.get<int64_t>();
        } else if (val.is_number_float()) {
            ov.tag = LLAMA_KV_OVERRIDE_TYPE_FLOAT;
            ov.val_f64 = val.get<double>();
        } else if (val.is_string()) {
            const std::string s = val.get<std::string>();
            if (s.size() >= sizeof(ov.val_str)) {
                err_out = "kv_override string too long for key: " + key;
                return false;
            }
            ov.tag = LLAMA_KV_OVERRIDE_TYPE_STR;
            std::strncpy(ov.val_str, s.c_str(), sizeof(ov.val_str) - 1);
            ov.val_str[sizeof(ov.val_str) - 1] = '\0';
        } else {
            err_out = "Unsupported kv_override value type for key: " + key;
            return false;
        }
        out.push_back(ov);
    }
    if (!out.empty()) {
        llama_model_kv_override sentinel{};
        sentinel.key[0] = '\0';
        out.push_back(sentinel);
    }
    return true;
}

std::mutex & model_load_init_mutex() {
    static std::mutex mtx;
    return mtx;
}

std::mutex & htp_arbiter_mutex() {
    static std::mutex mtx;
    return mtx;
}

struct DenseSlotManager::Slot {
    int64_t                   handle = 0;
    std::string               model_path;
    AuxBackendMode            effective_backend = AuxBackendMode::CPU_KLEIDIAI;
    int32_t                   n_ctx = 4096;
    int32_t                   n_threads = 4;
    int64_t                   estimated_bytes = 0;
    llama_model *             model = nullptr;
    llama_context *           ctx = nullptr;
    common_chat_templates_ptr templates;

    mutable std::mutex        exec_mtx;
    std::atomic<uint64_t>     completions{0};
    std::atomic<double>       last_tok_per_s{0.0};

    ~Slot() {
        templates.reset();
        if (ctx) {
            llama_free(ctx);
            ctx = nullptr;
        }
        if (model) {
            llama_model_free(model);
            model = nullptr;
        }
    }
};

struct DenseSlotManager::Impl {
    mutable std::mutex                                 slots_mtx;
    std::atomic<int64_t>                               next_handle{1};
    std::unordered_map<int64_t, std::shared_ptr<Slot>> slots;
};

DenseSlotManager::DenseSlotManager() : impl_(std::make_unique<Impl>()) {}
DenseSlotManager::~DenseSlotManager() { close_all(); }

int64_t DenseSlotManager::open_slot(const AuxSlotConfig & cfg, std::string & err_out) {
    if (cfg.model_path.empty()) {
        err_out = "Empty auxiliary model path";
        return 0;
    }
    const int64_t fsize = file_size_bytes(cfg.model_path);
    if (fsize <= 0) {
        err_out = "Auxiliary model file missing or unreadable: " + cfg.model_path;
        return 0;
    }

    std::vector<llama_model_kv_override> kv_overrides;
    if (!parse_kv_overrides_json(cfg.kv_overrides_json, kv_overrides, err_out)) {
        return 0;
    }

    auto slot = std::make_shared<Slot>();
    slot->model_path = cfg.model_path;
    slot->n_ctx      = std::clamp<int32_t>(cfg.n_ctx > 0 ? cfg.n_ctx : 4096, 512, 32768);
    slot->n_threads  = std::clamp<int32_t>(cfg.n_threads > 0 ? cfg.n_threads : 4, 1, 8);

    AuxBackendMode desired = cfg.backend_mode;
    if (desired == AuxBackendMode::HTP_ARBITED && cfg.low_vmem) {
        LOGw("AuxSlot: downgrading HTP_ARBITED -> CPU_KLEIDIAI on low_vmem device");
        desired = AuxBackendMode::CPU_KLEIDIAI;
    }

    llama_model_params mparams = llama_model_default_params();
    mparams.use_mmap = true;
    if (!kv_overrides.empty()) {
        mparams.kv_overrides = kv_overrides.data();
    }

    ggml_backend_dev_t devs[2] = { nullptr, nullptr };
    AuxBackendMode effective = desired;
    if (desired == AuxBackendMode::HTP_ARBITED) {
        ggml_backend_dev_t htp0 = ggml_backend_dev_by_name("HTP0");
        if (htp0) {
            devs[0] = htp0;
            mparams.devices = devs;
            mparams.n_gpu_layers = 99;
        } else {
            effective = AuxBackendMode::CPU_KLEIDIAI;
            mparams.devices = g_aux_cpu_only_devices;
            mparams.n_gpu_layers = 0;
        }
    } else if (desired == AuxBackendMode::VULKAN_GPU) {
        ggml_backend_dev_t vk0 = find_aux_vulkan_device();
        if (vk0) {
            devs[0] = vk0;
            mparams.devices = devs;
            mparams.n_gpu_layers = 99;
        } else {
            effective = AuxBackendMode::CPU_KLEIDIAI;
            mparams.devices = g_aux_cpu_only_devices;
            mparams.n_gpu_layers = 0;
        }
    } else {
        mparams.devices = g_aux_cpu_only_devices;
        mparams.n_gpu_layers = 0;
    }

    // Serialize model load initialization with primary MoeRuntime init so
    // process-wide LLAMA_MOE_* env mutations never bleed into dense aux slots.
    {
        std::lock_guard<std::mutex> init_lk(model_load_init_mutex());
        std::unique_lock<std::mutex> htp_lk;
        if (effective == AuxBackendMode::HTP_ARBITED) {
            htp_lk = std::unique_lock<std::mutex>(htp_arbiter_mutex());
        }

        slot->model = llama_model_load_from_file(cfg.model_path.c_str(), mparams);
        if (!slot->model && effective != AuxBackendMode::CPU_KLEIDIAI) {
            LOGw("AuxSlot: %s load failed for %s; falling back to CPU_KLEIDIAI",
                 aux_backend_name(effective), cfg.model_path.c_str());
            effective = AuxBackendMode::CPU_KLEIDIAI;
            mparams.devices = g_aux_cpu_only_devices;
            mparams.n_gpu_layers = 0;
            if (htp_lk.owns_lock()) htp_lk.unlock();
            slot->model = llama_model_load_from_file(cfg.model_path.c_str(), mparams);
        }
        if (!slot->model) {
            err_out = "Failed to load auxiliary model: " + cfg.model_path;
            return 0;
        }

        llama_context_params cparams = llama_context_default_params();
        cparams.n_ctx           = (uint32_t) slot->n_ctx;
        cparams.n_batch         = 512;
        cparams.n_ubatch        = 256;
        cparams.n_threads       = slot->n_threads;
        cparams.n_threads_batch = slot->n_threads;
        cparams.no_perf         = true;
        cparams.op_offload      = (effective != AuxBackendMode::CPU_KLEIDIAI);

        slot->ctx = llama_init_from_model(slot->model, cparams);
        if (!slot->ctx) {
            err_out = "Failed to initialize auxiliary context for: " + cfg.model_path;
            return 0;
        }
        slot->templates = common_chat_templates_init(slot->model, "");
    }

    slot->effective_backend = effective;
    // File weight size + 256 MiB runtime/KV margin.
    slot->estimated_bytes = fsize + (256LL * 1024LL * 1024LL);
    slot->handle = impl_->next_handle.fetch_add(1, std::memory_order_relaxed);

    {
        std::lock_guard<std::mutex> lk(impl_->slots_mtx);
        impl_->slots.emplace(slot->handle, slot);
    }

    LOGi("AuxSlot opened: handle=%lld backend=%s n_ctx=%d threads=%d file=%.1fMB path=%s",
         (long long) slot->handle, aux_backend_name(slot->effective_backend),
         slot->n_ctx, slot->n_threads, fsize / (1024.0 * 1024.0), cfg.model_path.c_str());
    return slot->handle;
}

AuxCompletionResult DenseSlotManager::run_completion(int64_t handle, const AuxCompletionRequest & req) {
    AuxCompletionResult res{};
    std::shared_ptr<Slot> slot;
    {
        std::lock_guard<std::mutex> lk(impl_->slots_mtx);
        const auto it = impl_->slots.find(handle);
        if (it == impl_->slots.end()) {
            res.finish_reason = "error";
            res.error = "Auxiliary slot handle not found";
            return res;
        }
        slot = it->second;
    }

    std::lock_guard<std::mutex> exec_lk(slot->exec_mtx);
    const auto t0 = std::chrono::steady_clock::now();

    // Format prompt via model's chat template (with safe ChatML fallback).
    std::string prompt;
    if (slot->templates) {
        try {
            common_chat_templates_inputs inputs;
            if (!req.system_prompt.empty()) {
                common_chat_msg sys;
                sys.role = "system";
                sys.content = req.system_prompt;
                inputs.messages.push_back(std::move(sys));
            }
            common_chat_msg usr;
            usr.role = "user";
            usr.content = req.user_prompt;
            inputs.messages.push_back(std::move(usr));
            inputs.add_generation_prompt = true;
            inputs.enable_thinking = req.enable_thinking;
            inputs.use_jinja = true;
            if (!req.json_schema.empty()) {
                inputs.json_schema = req.json_schema;
            }
            const auto params = common_chat_templates_apply(slot->templates.get(), inputs);
            prompt = params.prompt;
        } catch (const std::exception & e) {
            LOGw("AuxSlot[%lld]: chat template apply failed (%s), using ChatML fallback",
                 (long long) handle, e.what());
        }
    }
    if (prompt.empty()) {
        if (!req.system_prompt.empty()) {
            prompt += "<|im_start|>system\n" + req.system_prompt + "<|im_end|>\n";
        }
        prompt += "<|im_start|>user\n" + req.user_prompt + "<|im_end|>\n<|im_start|>assistant\n";
    }

    const llama_vocab * vocab = llama_model_get_vocab(slot->model);
    std::vector<llama_token> tokens = common_tokenize(slot->ctx, prompt, /*add_special=*/true, /*parse_special=*/true);
    if (tokens.empty()) {
        res.finish_reason = "error";
        res.error = "Prompt tokenized to zero tokens";
        return res;
    }

    const int32_t max_tokens = std::clamp<int32_t>(req.max_tokens > 0 ? req.max_tokens : 256, 1, slot->n_ctx / 2);
    const int32_t max_prompt = std::max<int32_t>(64, slot->n_ctx - max_tokens - 16);
    if ((int32_t) tokens.size() > max_prompt) {
        tokens.resize((size_t) max_prompt);
    }
    res.prompt_tokens = (int32_t) tokens.size();

    llama_memory_clear(llama_get_memory(slot->ctx), /*data=*/true);

    common_params_sampling sparams;
    sparams.temp = std::clamp(req.temperature, 0.0f, 1.5f);
    sparams.top_k = sparams.temp <= 0.0f ? 1 : 40;
    sparams.top_p = 0.95f;
    sparams.seed = 42;
    common_sampler * sampler = common_sampler_init(slot->model, sparams);
    if (!sampler) {
        res.finish_reason = "error";
        res.error = "Failed to create auxiliary sampler";
        return res;
    }

    auto cleanup_sampler = [&]() {
        if (sampler) {
            common_sampler_free(sampler);
            sampler = nullptr;
        }
    };

    const int32_t batch_cap = std::min<int32_t>(512, std::max<int32_t>(1, (int32_t) tokens.size()));
    llama_batch batch = llama_batch_init(batch_cap, 0, 1);

    // Arbitrate HTP0 access if this slot executes on Hexagon.
    std::unique_lock<std::mutex> htp_lk;
    if (slot->effective_backend == AuxBackendMode::HTP_ARBITED) {
        htp_lk = std::unique_lock<std::mutex>(htp_arbiter_mutex());
    }

    // Prefill prompt in chunks.
    int32_t pos = 0;
    for (size_t offset = 0; offset < tokens.size(); offset += (size_t) batch_cap) {
        const size_t n_chunk = std::min<size_t>((size_t) batch_cap, tokens.size() - offset);
        common_batch_clear(batch);
        for (size_t i = 0; i < n_chunk; ++i) {
            const bool is_last = (offset + i + 1 == tokens.size());
            common_batch_add(batch, tokens[offset + i], pos++, { 0 }, is_last);
        }
        if (llama_decode(slot->ctx, batch) != 0) {
            llama_batch_free(batch);
            cleanup_sampler();
            res.finish_reason = "error";
            res.error = "Auxiliary prompt decode failed";
            return res;
        }
    }

    // Autoregressive generation loop.
    std::string out_text;
    res.finish_reason = "length";
    const auto t_gen_start = std::chrono::steady_clock::now();
    for (int32_t step = 0; step < max_tokens; ++step) {
        const llama_token id = common_sampler_sample(sampler, slot->ctx, -1);
        common_sampler_accept(sampler, id, /*accept_grammar=*/true);

        if (llama_vocab_is_eog(vocab, id)) {
            res.finish_reason = "stop";
            break;
        }
        out_text += common_token_to_piece(slot->ctx, id, /*special=*/false);
        res.gen_tokens++;

        if (pos >= slot->n_ctx - 1) {
            res.finish_reason = "length";
            break;
        }
        common_batch_clear(batch);
        common_batch_add(batch, id, pos++, { 0 }, true);
        if (llama_decode(slot->ctx, batch) != 0) {
            llama_batch_free(batch);
            cleanup_sampler();
            res.finish_reason = "error";
            res.error = "Auxiliary token decode failed";
            return res;
        }
    }

    llama_batch_free(batch);
    cleanup_sampler();

    const auto t_end = std::chrono::steady_clock::now();
    res.elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_end - t0).count();
    const double gen_s = std::chrono::duration<double>(t_end - t_gen_start).count();
    if (res.gen_tokens > 0 && gen_s > 0.0) {
        slot->last_tok_per_s.store(res.gen_tokens / gen_s, std::memory_order_relaxed);
    }
    slot->completions.fetch_add(1, std::memory_order_relaxed);

    res.ok = true;
    res.text = std::move(out_text);
    return res;
}

bool DenseSlotManager::close_slot(int64_t handle) {
    std::shared_ptr<Slot> removed;
    {
        std::lock_guard<std::mutex> lk(impl_->slots_mtx);
        const auto it = impl_->slots.find(handle);
        if (it == impl_->slots.end()) return false;
        removed = std::move(it->second);
        impl_->slots.erase(it);
    }
    // Destroying `removed` outside `slots_mtx` safely releases native buffers
    // once any in-flight completion releases its shared_ptr.
    LOGi("AuxSlot closed: handle=%lld path=%s", (long long) handle, removed->model_path.c_str());
    return true;
}

void DenseSlotManager::close_all() {
    std::unordered_map<int64_t, std::shared_ptr<Slot>> old_slots;
    {
        std::lock_guard<std::mutex> lk(impl_->slots_mtx);
        old_slots.swap(impl_->slots);
    }
    old_slots.clear();
}

std::string DenseSlotManager::slot_stats_json(int64_t handle) const {
    std::shared_ptr<Slot> slot;
    {
        std::lock_guard<std::mutex> lk(impl_->slots_mtx);
        const auto it = impl_->slots.find(handle);
        if (it != impl_->slots.end()) {
            slot = it->second;
        }
    }
    if (!slot) {
        return nlohmann::json{ { "open", false }, { "handle", handle } }.dump();
    }
    return nlohmann::json{
        { "open",            true },
        { "handle",          slot->handle },
        { "model_path",      slot->model_path },
        { "backend",         aux_backend_name(slot->effective_backend) },
        { "n_ctx",           slot->n_ctx },
        { "n_threads",       slot->n_threads },
        { "estimated_bytes", slot->estimated_bytes },
        { "completions",     slot->completions.load(std::memory_order_relaxed) },
        { "last_tok_per_s",  slot->last_tok_per_s.load(std::memory_order_relaxed) },
    }.dump();
}

int32_t DenseSlotManager::total_estimated_ram_mb() const {
    std::lock_guard<std::mutex> lk(impl_->slots_mtx);
    int64_t total_bytes = 0;
    for (const auto & kv : impl_->slots) {
        if (kv.second) {
            total_bytes += kv.second->estimated_bytes;
        }
    }
    return (int32_t) (total_bytes / 1000000LL);
}

size_t DenseSlotManager::open_count() const {
    std::lock_guard<std::mutex> lk(impl_->slots_mtx);
    return impl_->slots.size();
}

DenseSlotManager & dense_slot_manager() {
    static DenseSlotManager mgr;
    return mgr;
}

} // namespace mobiinfer
