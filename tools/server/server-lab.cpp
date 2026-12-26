#include "server-lab.h"

#include "chat.h"
#include "sampling.h"
#include "src/llama-ext.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <limits>
#include <map>
#include <numeric>
#include <random>
#include <set>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

namespace {

static std::string sanitize_utf8_token(const std::string & raw) {
    const size_t valid_len = validate_utf8(raw);
    if (valid_len == raw.size()) {
        return raw;
    }
    // Replace trailing/invalid bytes with hex escape so JSON serialization never throws.
    std::string out = raw.substr(0, valid_len);
    static const char * hex = "0123456789abcdef";
    for (size_t i = valid_len; i < raw.size(); ++i) {
        const uint8_t b = (uint8_t) raw[i];
        out += "\\x";
        out.push_back(hex[(b >> 4) & 0xF]);
        out.push_back(hex[b & 0xF]);
    }
    return out;
}

static std::string token_piece_safe(const llama_vocab * vocab, llama_token id) {
    if (!vocab || id < 0) {
        return "";
    }
    return sanitize_utf8_token(common_token_to_piece(vocab, id, false));
}

static int64_t now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
}

static bool is_aborted(const std::atomic<bool> * abort_flag, int64_t deadline_ms) {
    if (abort_flag && abort_flag->load(std::memory_order_acquire)) {
        return true;
    }
    if (deadline_ms > 0 && now_ms() >= deadline_ms) {
        return true;
    }
    return false;
}

static llama_tokens resolve_prompt_tokens(
        const json &              payload,
        const llama_vocab *       vocab,
        const server_chat_params * chat_params,
        std::string &             out_formatted_prompt) {
    if (!vocab) {
        throw std::runtime_error("Model vocabulary unavailable");
    }

    if (payload.contains("tokens") && payload["tokens"].is_array()) {
        llama_tokens toks;
        toks.reserve(payload["tokens"].size());
        for (const auto & item : payload["tokens"]) {
            toks.push_back(item.get<llama_token>());
        }
        out_formatted_prompt.clear();
        for (llama_token t : toks) {
            out_formatted_prompt += token_piece_safe(vocab, t);
        }
        return toks;
    }

    bool add_bos = true;
    if (payload.contains("add_special") && payload["add_special"].is_boolean()) {
        add_bos = payload["add_special"].get<bool>();
    }

    if (payload.contains("messages") && payload["messages"].is_array()) {
        if (chat_params && chat_params->tmpls) {
            common_chat_templates_inputs inputs;
            inputs.use_jinja        = chat_params->use_jinja;
            inputs.add_generation_prompt = payload.value("add_generation_prompt", true);
            inputs.enable_thinking  = payload.value("enable_thinking", chat_params->enable_thinking);
            for (const auto & m : payload["messages"]) {
                common_chat_msg msg;
                msg.role    = m.value("role", "user");
                msg.content = m.value("content", "");
                inputs.messages.push_back(std::move(msg));
            }
            const auto formatted = common_chat_templates_apply(chat_params->tmpls.get(), inputs);
            out_formatted_prompt = formatted.prompt;
            return common_tokenize(vocab, out_formatted_prompt, add_bos, true);
        }
        // Fallback when no chat template is loaded
        std::string combined;
        for (const auto & m : payload["messages"]) {
            combined += m.value("role", "user") + ": " + m.value("content", "") + "\n";
        }
        combined += "assistant: ";
        out_formatted_prompt = combined;
        return common_tokenize(vocab, out_formatted_prompt, add_bos, true);
    }

    if (payload.contains("prompt") && payload["prompt"].is_string()) {
        out_formatted_prompt = payload["prompt"].get<std::string>();
        return common_tokenize(vocab, out_formatted_prompt, add_bos, true);
    }

    throw std::invalid_argument("Request must provide 'prompt' (string), 'messages' (array), or 'tokens' (int array)");
}

static json serialize_activation_stats(const llama_neuron_activation_stats & st) {
    json top_abs = json::array();
    for (const auto & kv : st.top_abs) {
        top_abs.push_back({{"index", kv.first}, {"value", kv.second}});
    }
    json top_pos = json::array();
    for (const auto & kv : st.top_pos) {
        top_pos.push_back({{"index", kv.first}, {"value", kv.second}});
    }
    json top_neg = json::array();
    for (const auto & kv : st.top_neg) {
        top_neg.push_back({{"index", kv.first}, {"value", kv.second}});
    }
    json obj = {
        {"layer",              st.layer},
        {"site",               llama_lab_site_name(st.site)},
        {"dim",                st.dim},
        {"l2_norm",            st.l2_norm},
        {"rms",                st.rms},
        {"mean",               st.mean},
        {"std",                st.std_dev},
        {"max_abs",            st.max_abs},
        {"sparsity_near_zero", st.sparsity_near_zero},
        {"top_abs",            top_abs},
        {"top_pos",            top_pos},
        {"top_neg",            top_neg},
    };
    if (!st.raw.empty()) {
        obj["raw"] = st.raw;
    }
    return obj;
}

static json serialize_logit_lens(
        const std::vector<llama_logit_lens_layer> & layers,
        const llama_vocab *                         vocab) {
    json arr = json::array();
    for (const auto & ll : layers) {
        json toks = json::array();
        for (const auto & tp : ll.top_tokens) {
            toks.push_back({
                {"id",    tp.id},
                {"token", token_piece_safe(vocab, tp.id)},
                {"logit", tp.logit},
                {"prob",  tp.prob},
            });
        }
        arr.push_back({
            {"layer",       ll.layer},
            {"entropy",     ll.entropy},
            {"kl_to_final", ll.kl_to_final},
            {"top_tokens",  toks},
        });
    }
    return arr;
}

static json serialize_moe_routing(const std::vector<llama_moe_router_layer> & routing) {
    json arr = json::array();
    for (const auto & r : routing) {
        json top_probs = json::array();
        for (const auto & kv : r.top_probs) {
            top_probs.push_back({{"expert", kv.first}, {"prob", kv.second}});
        }
        arr.push_back({
            {"layer",            r.layer},
            {"n_expert",         r.n_expert},
            {"router_entropy",   r.router_entropy},
            {"selected_experts", r.selected_experts},
            {"selected_weights", r.selected_weights},
            {"top_probs",        top_probs},
        });
    }
    return arr;
}

static json serialize_directions_info(const server_lab_exec_context & ectx) {
    float scale = 0.0f;
    int32_t active_layers = 0;
    int32_t max_rank = 0;
    size_t bytes = 0;
    std::vector<llama_residual_proj_layer_info> layers;
    const bool active = llama_lab_get_directions_info(
            ectx.model, &scale, &active_layers, &max_rank, &bytes, &layers);

    json layer_arr = json::array();
    for (const auto & li : layers) {
        layer_arr.push_back({
            {"layer",         li.layer},
            {"attn_rank",     li.attn_rank},
            {"attn_strength", li.attn_strength},
            {"ffn_rank",      li.ffn_rank},
            {"ffn_strength",  li.ffn_strength},
        });
    }
    return json {
        {"active",        active},
        {"scale",         scale},
        {"active_layers", active_layers},
        {"max_rank",      max_rank},
        {"bytes",         bytes},
        {"source",        ectx.state ? ectx.state->directions_source : "none"},
        {"layers",        layer_arr},
    };
}

// Saved snapshot of model intervention + direction state for transactional auto-restore.
struct lab_state_snapshot {
    llama_lab_intervention_spec                  interventions;
    bool                                         had_interventions = false;
    std::string                                  directions_source;
    std::vector<llama_residual_proj_spec_entry>  live_directions_specs;
    float                                        directions_scale = 0.0f;
    std::string                                  loaded_rp_path;
    bool                                         had_directions = false;
};

static lab_state_snapshot capture_lab_snapshot(const server_lab_exec_context & ectx) {
    lab_state_snapshot snap;
    snap.had_interventions = llama_lab_get_interventions(ectx.model, snap.interventions);
    if (ectx.state) {
        snap.directions_source     = ectx.state->directions_source;
        snap.live_directions_specs = ectx.state->live_directions_specs;
        snap.directions_scale      = ectx.state->live_directions_scale;
    }
    if (ectx.loaded_rp_path) {
        snap.loaded_rp_path = *ectx.loaded_rp_path;
    }
    snap.had_directions = llama_model_has_residual_proj(ectx.model);
    if (snap.had_directions) {
        snap.directions_scale = llama_model_get_residual_proj_scale(ectx.model);
    }
    return snap;
}

static void restore_lab_snapshot(server_lab_exec_context & ectx, const lab_state_snapshot & snap) {
    if (snap.had_interventions && !snap.interventions.empty()) {
        (void) llama_lab_set_interventions(ectx.model, snap.interventions);
    } else {
        (void) llama_lab_clear_interventions(ectx.model);
    }

    if (snap.directions_source == "live" && !snap.live_directions_specs.empty()) {
        (void) llama_lab_set_directions(ectx.model, snap.live_directions_specs, snap.directions_scale);
    } else if (!snap.loaded_rp_path.empty() && snap.had_directions) {
        (void) llama_model_load_residual_proj(ectx.model, snap.loaded_rp_path.c_str(), snap.directions_scale);
        if (ectx.loaded_rp_path) {
            *ectx.loaded_rp_path = snap.loaded_rp_path;
        }
    } else {
        (void) llama_model_set_residual_proj_scale(ectx.model, 0.0f);
    }

    if (ectx.state) {
        ectx.state->directions_source     = snap.directions_source;
        ectx.state->live_directions_specs = snap.live_directions_specs;
        ectx.state->live_directions_scale = snap.directions_scale;
    }
}

struct lab_raii_restore_guard {
    server_lab_exec_context & ectx;
    lab_state_snapshot        snap;
    bool                      active      = true;
    bool                      clear_slots = true;

    lab_raii_restore_guard(server_lab_exec_context & ctx, bool enabled, bool clear_live_slots = true)
        : ectx(ctx), snap(capture_lab_snapshot(ctx)), active(enabled), clear_slots(clear_live_slots) {}

    ~lab_raii_restore_guard() {
        llama_lab_clear_probe(ectx.ctx);
        if (active) {
            restore_lab_snapshot(ectx, snap);
        }
        if (clear_slots && ectx.clear_all_slots) {
            ectx.clear_all_slots();
        }
    }
};

// Apply optional inline "interventions" and/or "directions" overrides for a single run.
static void apply_inline_overrides(
        server_lab_exec_context & ectx,
        const json &              spec_obj,
        int32_t                   n_embd) {
    if (spec_obj.contains("interventions")) {
        const auto & ji = spec_obj["interventions"];
        if (ji.is_null() || (ji.is_object() && ji.empty())) {
            llama_lab_clear_interventions(ectx.model);
        } else {
            const auto parsed = server_lab_parse_interventions(ji);
            if (llama_lab_set_interventions(ectx.model, parsed) != 0) {
                throw std::invalid_argument("Failed to compile inline interventions (check layer/index bounds)");
            }
        }
    }

    if (spec_obj.contains("directions")) {
        const auto & jd = spec_obj["directions"];
        if (jd.is_null() || (jd.is_object() && jd.empty())) {
            llama_model_set_residual_proj_scale(ectx.model, 0.0f);
        } else if (jd.is_object()) {
            const float scale = jd.value("scale", 1.0f);
            if (!std::isfinite(scale)) {
                throw std::invalid_argument("directions.scale must be finite");
            }
            if (jd.contains("entries") && jd["entries"].is_array()) {
                auto entries = server_lab_parse_direction_entries(jd["entries"], n_embd);
                if (llama_lab_set_directions(ectx.model, entries, scale) != 0) {
                    throw std::invalid_argument("Failed to load inline direction entries");
                }
            } else if (jd.contains("path") && jd["path"].is_string()) {
                const std::string path = jd["path"].get<std::string>();
                if (llama_model_load_residual_proj(ectx.model, path.c_str(), scale) != 0) {
                    throw std::invalid_argument("Failed to load residual projection path: " + path);
                }
            } else {
                if (llama_model_set_residual_proj_scale(ectx.model, scale) != 0) {
                    throw std::invalid_argument("No residual projection loaded to scale");
                }
            }
        }
    }
}

struct lab_run_output {
    std::vector<float>                    prompt_logits; // [n_vocab] logits at last prompt token
    std::vector<llama_lab_token_prob>     prompt_top_k;
    float                                 prompt_entropy = 0.0f;
    llama_neuron_probe_result             probe;
    std::vector<llama_logit_lens_layer>   logit_lens;

    std::vector<llama_token>              generated_tokens;
    std::string                           generated_text;
    std::string                           stop_reason = "none";
    bool                                  degeneracy_triggered = false;
    bool                                  nan_detected = false;
    int64_t                               prefill_ms = 0;
    int64_t                               decode_ms  = 0;
};

static llama_token sample_next_token_simple(
        const float *  logits,
        int32_t        n_vocab,
        float          temperature,
        int32_t        top_k,
        std::mt19937 & rng,
        bool &         out_has_nan) {
    out_has_nan = false;
    int32_t best = 0;
    float best_val = -std::numeric_limits<float>::infinity();
    for (int32_t i = 0; i < n_vocab; ++i) {
        if (!std::isfinite(logits[i])) {
            out_has_nan = true;
            return -1;
        }
        if (logits[i] > best_val) {
            best_val = logits[i];
            best = i;
        }
    }
    if (temperature <= 0.0f || top_k == 1) {
        return best;
    }

    const int32_t k = std::min<int32_t>(n_vocab, top_k > 0 ? top_k : 40);
    std::vector<int32_t> idxs((size_t) n_vocab);
    std::iota(idxs.begin(), idxs.end(), 0);
    std::partial_sort(idxs.begin(), idxs.begin() + k, idxs.end(), [&](int32_t a, int32_t b) {
        return logits[a] > logits[b];
    });

    std::vector<double> weights((size_t) k);
    double sum = 0.0;
    for (int32_t i = 0; i < k; ++i) {
        const double z = ((double) logits[idxs[(size_t) i]] - (double) best_val) / (double) temperature;
        const double w = std::exp(std::max(z, -80.0));
        weights[(size_t) i] = w;
        sum += w;
    }
    if (sum <= 0.0) {
        return best;
    }
    std::uniform_real_distribution<double> dist(0.0, sum);
    double r = dist(rng);
    for (int32_t i = 0; i < k; ++i) {
        r -= weights[(size_t) i];
        if (r <= 0.0) {
            return idxs[(size_t) i];
        }
    }
    return idxs[(size_t) (k - 1)];
}

// Run a single isolated prefill (+ optional probe/logit-lens + optional guarded generation).
// When use_scratch is true, executes inside llama_with_scratch_context(ectx.ctx, ...) so
// the live chat slot's KV cache is 100% preserved while sharing the idle owner's MoE bank.
static lab_run_output run_single_lab_pass_on_ctx(
        llama_context *                   run_ctx,
        server_lab_exec_context &         ectx,
        const llama_tokens &              prompt_tokens,
        const llama_neuron_probe_config & probe_cfg,
        int32_t                           logits_top_k,
        int32_t                           max_tokens,
        float                             temperature,
        int32_t                           sampling_top_k,
        uint32_t                          seed,
        bool                              degeneracy_guard,
        int64_t                           deadline_ms,
        bool                              is_scratch) {
    lab_run_output out;
    if (prompt_tokens.empty()) {
        throw std::invalid_argument("Prompt tokenized to 0 tokens");
    }

    const int32_t n_vocab = llama_vocab_n_tokens(ectx.vocab);
    const int32_t n_batch = std::max<int32_t>(1, is_scratch ? (int32_t) llama_n_ubatch(run_ctx) : ectx.n_batch);

    if (!is_scratch) {
        // Wipe KV / recurrent memory on all slots when reusing the owner context directly.
        if (ectx.clear_all_slots) {
            ectx.clear_all_slots();
        }
        common_context_seq_rm(run_ctx, -1, -1, -1);
    }

    // Enable probe during prefill so we capture the prompt's final token activations.
    if (probe_cfg.enabled) {
        llama_lab_set_probe(run_ctx, probe_cfg);
    } else {
        llama_lab_clear_probe(run_ctx);
    }

    const int64_t t_prefill_start = now_ms();
    const int32_t n_prompt = (int32_t) prompt_tokens.size();
    llama_batch batch = llama_batch_init(std::min(n_batch, n_prompt), 0, 1);
    struct BatchGuard {
        llama_batch & b;
        ~BatchGuard() { llama_batch_free(b); }
    } batch_guard{batch};

    for (int32_t pos = 0; pos < n_prompt; pos += n_batch) {
        if (is_aborted(ectx.abort_flag, deadline_ms)) {
            out.stop_reason = (ectx.abort_flag && ectx.abort_flag->load(std::memory_order_acquire))
                ? "aborted" : "timeout";
            llama_lab_clear_probe(run_ctx);
            return out;
        }
        const int32_t chunk = std::min(n_batch, n_prompt - pos);
        common_batch_clear(batch);
        for (int32_t i = 0; i < chunk; ++i) {
            const bool is_last = (pos + i == n_prompt - 1);
            common_batch_add(batch, prompt_tokens[(size_t) (pos + i)], pos + i, { 0 }, is_last);
        }
        const int rc = llama_decode(run_ctx, batch);
        if (rc != 0) {
            llama_lab_clear_probe(run_ctx);
            throw std::runtime_error("llama_decode failed during lab prefill (rc=" + std::to_string(rc) + ")");
        }
    }
    out.prefill_ms = std::max<int64_t>(0, now_ms() - t_prefill_start);

    const float * last_logits = llama_get_logits_ith(run_ctx, -1);
    if (!last_logits) {
        llama_lab_clear_probe(run_ctx);
        throw std::runtime_error("Failed to read logits after lab prefill");
    }

    out.prompt_logits.assign(last_logits, last_logits + n_vocab);
    for (float v : out.prompt_logits) {
        if (!std::isfinite(v)) {
            out.nan_detected = true;
            break;
        }
    }

    if (!out.nan_detected) {
        out.prompt_top_k = llama_lab_top_k_probs(
                out.prompt_logits.data(), n_vocab, logits_top_k, &out.prompt_entropy);
    }

    if (probe_cfg.enabled) {
        if (const auto * pr = llama_lab_get_probe_result(run_ctx)) {
            out.probe = *pr;
        }
        if (probe_cfg.logit_lens_top_k > 0 && !out.nan_detected) {
            (void) llama_lab_run_logit_lens(
                    run_ctx, out.prompt_logits.data(), probe_cfg.logit_lens_top_k, out.logit_lens);
        }
        // Disable probe during autoregressive token decode for maximum speed.
        llama_lab_clear_probe(run_ctx);
    }

    if (out.nan_detected) {
        out.stop_reason = "nan_logits";
        return out;
    }

    if (max_tokens <= 0) {
        out.stop_reason = "probe_only";
        return out;
    }

    // Guarded autoregressive generation loop.
    const int64_t t_dec_start = now_ms();
    std::mt19937 rng(seed);
    llama_batch step_batch = llama_batch_init(1, 0, 1);
    struct StepBatchGuard {
        llama_batch & b;
        ~StepBatchGuard() { llama_batch_free(b); }
    } step_guard{step_batch};

    const float * cur_logits = out.prompt_logits.data();
    int32_t cur_pos = n_prompt;
    out.stop_reason = "limit";

    for (int32_t step = 0; step < max_tokens; ++step) {
        if (is_aborted(ectx.abort_flag, deadline_ms)) {
            out.stop_reason = (ectx.abort_flag && ectx.abort_flag->load(std::memory_order_acquire))
                ? "aborted" : "timeout";
            break;
        }

        bool has_nan = false;
        const llama_token next_tok = sample_next_token_simple(
                cur_logits, n_vocab, temperature, sampling_top_k, rng, has_nan);
        if (has_nan || next_tok < 0) {
            out.nan_detected = true;
            out.stop_reason  = "nan_logits";
            break;
        }

        if (llama_vocab_is_eog(ectx.vocab, next_tok)) {
            out.stop_reason = "eos";
            break;
        }

        out.generated_tokens.push_back(next_tok);
        out.generated_text += token_piece_safe(ectx.vocab, next_tok);

        if (degeneracy_guard && server_lab_detect_degeneracy_loop(out.generated_tokens)) {
            out.degeneracy_triggered = true;
            out.stop_reason          = "degeneracy_loop";
            break;
        }

        if (step + 1 >= max_tokens) {
            break;
        }

        common_batch_clear(step_batch);
        common_batch_add(step_batch, next_tok, cur_pos++, { 0 }, true);
        const int rc = llama_decode(run_ctx, step_batch);
        if (rc != 0) {
            out.stop_reason = "decode_error";
            break;
        }
        cur_logits = llama_get_logits_ith(run_ctx, -1);
        if (!cur_logits) {
            out.stop_reason = "decode_error";
            break;
        }
    }

    out.decode_ms = std::max<int64_t>(0, now_ms() - t_dec_start);
    return out;
}

static bool can_use_scratch_context(
        const server_lab_exec_context & ectx,
        const json &                    payload,
        size_t                          n_prompt,
        int32_t                         max_tokens) {
    if (!ectx.allow_scratch_context || !payload.value("preserve_chat_kv", true)) {
        return false;
    }
    const size_t needed = n_prompt + (size_t) std::max(0, max_tokens) + 16;
    return needed <= 512;
}

static lab_run_output run_single_lab_pass(
        server_lab_exec_context &         ectx,
        const llama_tokens &              prompt_tokens,
        const llama_neuron_probe_config & probe_cfg,
        int32_t                           logits_top_k,
        int32_t                           max_tokens,
        float                             temperature,
        int32_t                           sampling_top_k,
        uint32_t                          seed,
        bool                              degeneracy_guard,
        int64_t                           deadline_ms,
        bool                              use_scratch = false) {
    if (use_scratch) {
        const uint32_t needed = (uint32_t) (prompt_tokens.size() + (size_t) std::max(0, max_tokens) + 16);
        const uint32_t scratch_ctx_n = std::max<uint32_t>(128, ((needed + 63u) / 64u) * 64u);
        auto sparams = llama_context_default_params();
        sparams.n_ctx              = scratch_ctx_n;
        sparams.n_batch            = std::min<uint32_t>(64, scratch_ctx_n);
        sparams.n_ubatch           = sparams.n_batch;
        sparams.n_threads          = 4;
        sparams.n_threads_batch    = 4;
        sparams.kv_paged_explicit  = true;
        sparams.kv_paged           = false;

        lab_run_output out;
        llama_with_scratch_context(ectx.ctx, sparams, [&](llama_context * sctx) {
            out = run_single_lab_pass_on_ctx(
                    sctx, ectx, prompt_tokens, probe_cfg, logits_top_k, max_tokens,
                    temperature, sampling_top_k, seed, degeneracy_guard, deadline_ms,
                    /*is_scratch=*/true);
        });
        return out;
    }
    return run_single_lab_pass_on_ctx(
            ectx.ctx, ectx, prompt_tokens, probe_cfg, logits_top_k, max_tokens,
            temperature, sampling_top_k, seed, degeneracy_guard, deadline_ms,
            /*is_scratch=*/false);
}

static json serialize_run_summary(
        const lab_run_output & run,
        const llama_vocab *    vocab,
        bool                   include_probe) {
    json top_k = json::array();
    for (const auto & tp : run.prompt_top_k) {
        top_k.push_back({
            {"id",    tp.id},
            {"token", token_piece_safe(vocab, tp.id)},
            {"logit", tp.logit},
            {"prob",  tp.prob},
        });
    }
    json obj = {
        {"text",                 run.generated_text},
        {"tokens",               run.generated_tokens},
        {"n_tokens",             run.generated_tokens.size()},
        {"stop_reason",          run.stop_reason},
        {"degeneracy_triggered", run.degeneracy_triggered},
        {"nan_detected",         run.nan_detected},
        {"prefill_ms",           run.prefill_ms},
        {"decode_ms",            run.decode_ms},
        {"prompt_entropy",       run.prompt_entropy},
        {"prompt_top_k",         top_k},
    };
    if (include_probe) {
        json acts = json::array();
        for (const auto & a : run.probe.activations) {
            acts.push_back(serialize_activation_stats(a));
        }
        obj["activations"] = acts;
        obj["logit_lens"]  = serialize_logit_lens(run.logit_lens, vocab);
        obj["moe_routing"] = serialize_moe_routing(run.probe.moe_routing);
    }
    return obj;
}

} // namespace

//
// Public parsing / serialization helpers
//

bool server_lab_op_from_name(const std::string & name, server_lab_op & out) {
    if (name == "info")          { out = SERVER_LAB_OP_INFO;              return true; }
    if (name == "state")         { out = SERVER_LAB_OP_GET_STATE;         return true; }
    if (name == "interventions") { out = SERVER_LAB_OP_SET_INTERVENTIONS; return true; }
    if (name == "directions")    { out = SERVER_LAB_OP_SET_DIRECTIONS;    return true; }
    if (name == "probe")         { out = SERVER_LAB_OP_PROBE;             return true; }
    if (name == "compare")       { out = SERVER_LAB_OP_COMPARE;           return true; }
    if (name == "sweep")         { out = SERVER_LAB_OP_SWEEP;             return true; }
    if (name == "reset")         { out = SERVER_LAB_OP_RESET;             return true; }
    return false;
}

llama_lab_intervention_spec server_lab_parse_interventions(const json & j) {
    if (!j.is_object()) {
        throw std::invalid_argument("Interventions payload must be a JSON object");
    }
    llama_lab_intervention_spec spec;

    if (j.contains("neurons") && j["neurons"].is_array()) {
        for (const auto & item : j["neurons"]) {
            if (!item.is_object()) {
                throw std::invalid_argument("Each entry in 'neurons' must be an object");
            }
            llama_lab_neuron_rule r;
            r.layer = item.at("layer").get<int32_t>();
            const std::string site_str = item.value("site", "residual_post_ffn");
            if (!llama_lab_site_from_name(site_str, r.site)) {
                throw std::invalid_argument("Unknown neuron hook site: " + site_str);
            }
            const std::string op_str = item.value("op", "zero");
            if (!llama_lab_op_from_name(op_str, r.op)) {
                throw std::invalid_argument("Unknown neuron op: " + op_str);
            }
            if (item.contains("indices") && item["indices"].is_array()) {
                for (const auto & idx : item["indices"]) {
                    r.indices.push_back(idx.get<int32_t>());
                }
            }
            r.value = item.value("value", 0.0f);
            if (item.contains("values") && item["values"].is_array()) {
                for (const auto & v : item["values"]) {
                    r.values.push_back(v.get<float>());
                }
            }
            spec.neurons.push_back(std::move(r));
        }
    }

    if (j.contains("heads") && j["heads"].is_array()) {
        for (const auto & item : j["heads"]) {
            if (!item.is_object()) {
                throw std::invalid_argument("Each entry in 'heads' must be an object");
            }
            llama_lab_head_rule r;
            r.layer = item.at("layer").get<int32_t>();
            if (item.contains("heads") && item["heads"].is_array()) {
                for (const auto & h : item["heads"]) {
                    r.heads.push_back(h.get<int32_t>());
                }
            }
            const std::string op_str = item.value("op", "zero");
            if (op_str == "zero" || op_str == "ablate") {
                r.scale = 0.0f;
            } else {
                r.scale = item.value("scale", item.value("value", 0.0f));
            }
            spec.heads.push_back(std::move(r));
        }
    }

    if (j.contains("experts") && j["experts"].is_array()) {
        for (const auto & item : j["experts"]) {
            if (!item.is_object()) {
                throw std::invalid_argument("Each entry in 'experts' must be an object");
            }
            llama_lab_moe_rule r;
            r.layer = item.at("layer").get<int32_t>();
            const std::string op_str = item.value("op", "disable");
            if (!llama_lab_moe_op_from_name(op_str, r.op)) {
                throw std::invalid_argument("Unknown MoE expert op: " + op_str);
            }
            if (item.contains("experts") && item["experts"].is_array()) {
                for (const auto & e : item["experts"]) {
                    r.experts.push_back(e.get<int32_t>());
                }
            }
            r.value = item.value("value", 0.0f);
            spec.experts.push_back(std::move(r));
        }
    }

    return spec;
}

json server_lab_interventions_to_json(const llama_lab_intervention_spec & spec) {
    json neurons = json::array();
    for (const auto & r : spec.neurons) {
        json o = {
            {"layer",   r.layer},
            {"site",    llama_lab_site_name(r.site)},
            {"op",      llama_lab_op_name(r.op)},
            {"indices", r.indices},
            {"value",   r.value},
        };
        if (!r.values.empty()) {
            o["values"] = r.values;
        }
        neurons.push_back(std::move(o));
    }

    json heads = json::array();
    for (const auto & r : spec.heads) {
        heads.push_back({
            {"layer", r.layer},
            {"heads", r.heads},
            {"op",    r.scale == 0.0f ? "zero" : "scale"},
            {"scale", r.scale},
        });
    }

    json experts = json::array();
    for (const auto & r : spec.experts) {
        experts.push_back({
            {"layer",   r.layer},
            {"experts", r.experts},
            {"op",      llama_lab_moe_op_name(r.op)},
            {"value",   r.value},
        });
    }

    return json {
        {"neurons", neurons},
        {"heads",   heads},
        {"experts", experts},
    };
}

std::vector<llama_residual_proj_spec_entry> server_lab_parse_direction_entries(
        const json & j_entries,
        int32_t      n_embd) {
    if (!j_entries.is_array()) {
        throw std::invalid_argument("'entries' must be an array");
    }
    std::vector<llama_residual_proj_spec_entry> out;
    out.reserve(j_entries.size());

    for (const auto & item : j_entries) {
        if (!item.is_object()) {
            throw std::invalid_argument("Each direction entry must be an object");
        }
        llama_residual_proj_spec_entry e;
        e.layer          = item.at("layer").get<int32_t>();
        e.strength       = item.value("strength", 1.0f);
        e.orthonormalize = item.value("orthonormalize", true);

        const std::string sub = item.value("sublayer", "both");
        if (sub == "attn") {
            e.sublayer = 0;
        } else if (sub == "ffn") {
            e.sublayer = 1;
        } else if (sub == "both") {
            e.sublayer = 2;
        } else {
            throw std::invalid_argument("Unknown direction sublayer: " + sub + " (expected attn, ffn, or both)");
        }

        if (!item.contains("vectors") || !item["vectors"].is_array() || item["vectors"].empty()) {
            throw std::invalid_argument("Direction entry requires non-empty 'vectors' array");
        }
        const auto & vecs = item["vectors"];
        // Accept either a single vector [float, ...] or a list of basis vectors [[float, ...], ...]
        if (vecs[0].is_number()) {
            if ((int32_t) vecs.size() != n_embd) {
                throw std::invalid_argument("Direction vector length must equal model n_embd (" + std::to_string(n_embd) + ")");
            }
            e.rank = 1;
            e.basis_row_major.reserve((size_t) n_embd);
            for (const auto & v : vecs) {
                e.basis_row_major.push_back(v.get<float>());
            }
        } else {
            e.rank = (int32_t) vecs.size();
            e.basis_row_major.reserve((size_t) e.rank * (size_t) n_embd);
            for (const auto & row : vecs) {
                if (!row.is_array() || (int32_t) row.size() != n_embd) {
                    throw std::invalid_argument("Each direction vector must have length n_embd (" + std::to_string(n_embd) + ")");
                }
                for (const auto & v : row) {
                    e.basis_row_major.push_back(v.get<float>());
                }
            }
        }
        out.push_back(std::move(e));
    }
    return out;
}

llama_neuron_probe_config server_lab_parse_probe_config(const json & j) {
    llama_neuron_probe_config cfg;
    if (!j.is_object()) {
        return cfg;
    }
    cfg.enabled             = j.value("enabled", true);
    cfg.capture_residual    = j.value("capture_residual", true);
    cfg.capture_attn_out    = j.value("capture_attn_out", false);
    cfg.capture_ffn_out     = j.value("capture_ffn_out", false);
    cfg.capture_ffn_hidden  = j.value("capture_ffn_hidden", false);
    cfg.capture_moe_router  = j.value("capture_moe_router", false);
    cfg.top_k_neurons       = std::clamp(j.value("top_k_neurons", 16), 0, 256);
    cfg.return_raw_residual = j.value("return_raw_residual", false);
    cfg.raw_dim_limit       = std::max(0, j.value("raw_dim_limit", 0));
    cfg.logit_lens_top_k    = std::clamp(j.value("logit_lens_top_k", 0), 0, 64);

    if (j.contains("layers") && j["layers"].is_array()) {
        for (const auto & l : j["layers"]) {
            cfg.layers.push_back(l.get<int32_t>());
        }
    }
    return cfg;
}

bool server_lab_detect_degeneracy_loop(
        const std::vector<llama_token> & tokens,
        int32_t                          max_single_repeat,
        int32_t                          max_ngram_repeats) {
    const int32_t n = (int32_t) tokens.size();
    if (n <= 0) {
        return false;
    }
    // 1. Consecutive identical token run (e.g., "the the the the ...")
    if (max_single_repeat > 1 && n >= max_single_repeat) {
        const llama_token last = tokens[(size_t) (n - 1)];
        bool all_same = true;
        for (int32_t i = n - max_single_repeat; i < n; ++i) {
            if (tokens[(size_t) i] != last) {
                all_same = false;
                break;
            }
        }
        if (all_same) {
            return true;
        }
    }
    // 2. Periodic n-gram cycle of length k in [2..8] repeated max_ngram_repeats times at tail
    if (max_ngram_repeats > 1) {
        for (int32_t k = 2; k <= 8; ++k) {
            const int32_t span = k * max_ngram_repeats;
            if (n < span) {
                continue;
            }
            bool cycle = true;
            for (int32_t i = 0; i < span - k; ++i) {
                if (tokens[(size_t) (n - 1 - i)] != tokens[(size_t) (n - 1 - i - k)]) {
                    cycle = false;
                    break;
                }
            }
            if (cycle) {
                return true;
            }
        }
    }
    return false;
}

//
// Main Neuron Laboratory dispatcher
//

server_lab_exec_result server_lab_execute(
        server_lab_op             op,
        const json &              payload,
        server_lab_exec_context & ectx) {
    server_lab_exec_result res;
    if (!ectx.model || !ectx.ctx || !ectx.vocab || !ectx.state) {
        res.ok = false;
        res.http_status = 503;
        res.error_msg = "Model or inference context is not loaded";
        return res;
    }

    llama_lab_model_arch_info arch;
    if (!llama_lab_get_model_arch_info(ectx.model, arch)) {
        res.ok = false;
        res.http_status = 500;
        res.error_msg = "Failed to query model architecture metadata";
        return res;
    }

    try {
        switch (op) {
            case SERVER_LAB_OP_INFO: {
                llama_lab_intervention_spec cur_spec;
                int32_t active_layers = 0;
                size_t active_bytes = 0;
                const bool has_iv = llama_lab_get_interventions(ectx.model, cur_spec, &active_layers, &active_bytes);

                res.ok = true;
                res.body = {
                    {"api_version", "1.0"},
                    {"lab_epoch",   ectx.state->epoch},
                    {"model", {
                        {"name",             ectx.model_name},
                        {"arch",             arch.arch_name},
                        {"n_layer",          arch.n_layer},
                        {"n_embd",           arch.n_embd},
                        {"n_ff",             arch.n_ff},
                        {"n_head",           arch.n_head},
                        {"n_head_kv",        arch.n_head_kv},
                        {"n_embd_head",      arch.n_embd_head},
                        {"n_vocab",          arch.n_vocab},
                        {"is_moe",           arch.n_expert > 0},
                        {"n_expert",         arch.n_expert},
                        {"n_expert_used",    arch.n_expert_used},
                        {"n_ff_exp",         arch.n_ff_exp},
                        {"n_ff_shexp",       arch.n_ff_shexp},
                        {"recurrent_layers", arch.recurrent_layers},
                    }},
                    {"capabilities", {
                        {"sites", json::array({
                            "residual_post_attn",
                            "residual_post_ffn",
                            "attn_out",
                            "ffn_out",
                            "ffn_hidden",
                        })},
                        {"neuron_ops", json::array({"zero", "scale", "clamp", "add"})},
                        {"head_ops",   json::array({"zero", "scale"})},
                        {"expert_ops", json::array({"disable", "force", "bias", "scale_weight"})},
                        {"directional_ablation", true},
                        {"logit_lens",           true},
                        {"moe_router_telemetry", arch.n_expert > 0},
                        {"ab_compare",           true},
                        {"causal_sweep",         true},
                        {"hard_reset",           true},
                        {"degeneracy_watchdog",  true},
                    }},
                    {"active", {
                        {"interventions_active", has_iv},
                        {"intervention_layers",  active_layers},
                        {"intervention_bytes",   active_bytes},
                        {"directions",           serialize_directions_info(ectx)},
                    }},
                    {"runtime", {
                        {"n_ctx_slot",   ectx.n_ctx_slot},
                        {"slots_total",  ectx.n_slots_total},
                        {"slots_busy",   ectx.n_slots_busy},
                    }},
                };
                return res;
            }

            case SERVER_LAB_OP_GET_STATE: {
                llama_lab_intervention_spec cur_spec;
                int32_t active_layers = 0;
                size_t active_bytes = 0;
                const bool has_iv = llama_lab_get_interventions(ectx.model, cur_spec, &active_layers, &active_bytes);

                res.ok = true;
                res.body = {
                    {"lab_epoch", ectx.state->epoch},
                    {"interventions", {
                        {"active",        has_iv},
                        {"active_layers", active_layers},
                        {"bytes",         active_bytes},
                        {"rules",         server_lab_interventions_to_json(cur_spec)},
                    }},
                    {"directions", serialize_directions_info(ectx)},
                };
                return res;
            }

            case SERVER_LAB_OP_SET_INTERVENTIONS: {
                const std::string mode = payload.value("mode", "replace");
                llama_lab_intervention_spec next_spec = server_lab_parse_interventions(payload);

                if (mode == "merge") {
                    llama_lab_intervention_spec prev_spec;
                    if (llama_lab_get_interventions(ectx.model, prev_spec)) {
                        prev_spec.neurons.insert(prev_spec.neurons.end(), next_spec.neurons.begin(), next_spec.neurons.end());
                        prev_spec.heads.insert(prev_spec.heads.end(), next_spec.heads.begin(), next_spec.heads.end());
                        prev_spec.experts.insert(prev_spec.experts.end(), next_spec.experts.begin(), next_spec.experts.end());
                        next_spec = std::move(prev_spec);
                    }
                } else if (mode != "replace") {
                    throw std::invalid_argument("Invalid mode '" + mode + "' (expected 'replace' or 'merge')");
                }

                if (llama_lab_set_interventions(ectx.model, next_spec) != 0) {
                    throw std::invalid_argument("Failed to compile neuron lab interventions");
                }
                ectx.state->epoch++;
                if (ectx.clear_all_slots) {
                    ectx.clear_all_slots();
                }

                llama_lab_intervention_spec active_spec;
                int32_t active_layers = 0;
                size_t active_bytes = 0;
                const bool active = llama_lab_get_interventions(ectx.model, active_spec, &active_layers, &active_bytes);

                res.ok = true;
                res.body = {
                    {"ok",            true},
                    {"lab_epoch",     ectx.state->epoch},
                    {"active",        active},
                    {"active_layers", active_layers},
                    {"bytes",         active_bytes},
                    {"rules",         server_lab_interventions_to_json(active_spec)},
                };
                return res;
            }

            case SERVER_LAB_OP_SET_DIRECTIONS: {
                const float scale = payload.value("scale", 1.0f);
                if (!std::isfinite(scale)) {
                    throw std::invalid_argument("'scale' must be finite");
                }

                if (payload.contains("clear") && payload["clear"].get<bool>()) {
                    (void) llama_model_load_residual_proj(ectx.model, "", 0.0f);
                    ectx.state->directions_source = "none";
                    ectx.state->live_directions_specs.clear();
                    ectx.state->live_directions_scale = 0.0f;
                    if (ectx.loaded_rp_path) ectx.loaded_rp_path->clear();
                } else if (payload.contains("entries") && payload["entries"].is_array()) {
                    auto entries = server_lab_parse_direction_entries(payload["entries"], arch.n_embd);
                    if (llama_lab_set_directions(ectx.model, entries, scale) != 0) {
                        throw std::invalid_argument("Failed to compile directional projection bases");
                    }
                    ectx.state->directions_source     = entries.empty() ? "none" : "live";
                    ectx.state->live_directions_specs = std::move(entries);
                    ectx.state->live_directions_scale = scale;
                    if (ectx.loaded_rp_path) ectx.loaded_rp_path->clear();
                } else if (payload.contains("path") && payload["path"].is_string()) {
                    const std::string path = payload["path"].get<std::string>();
                    if (llama_model_load_residual_proj(ectx.model, path.c_str(), scale) != 0) {
                        throw std::invalid_argument("Failed to load residual projection file: " + path);
                    }
                    ectx.state->directions_source = path.empty() ? "none" : ("file:" + path);
                    ectx.state->live_directions_specs.clear();
                    ectx.state->live_directions_scale = scale;
                    if (ectx.loaded_rp_path) *ectx.loaded_rp_path = path;
                } else {
                    if (llama_model_set_residual_proj_scale(ectx.model, scale) != 0) {
                        throw std::invalid_argument("No directional projection loaded; provide 'entries' or 'path'");
                    }
                    ectx.state->live_directions_scale = scale;
                }

                ectx.state->epoch++;
                if (ectx.clear_all_slots) {
                    ectx.clear_all_slots();
                }

                res.ok = true;
                res.body = {
                    {"ok",         true},
                    {"lab_epoch",  ectx.state->epoch},
                    {"directions", serialize_directions_info(ectx)},
                };
                return res;
            }

            case SERVER_LAB_OP_PROBE: {
                std::string formatted_prompt;
                const llama_tokens tokens = resolve_prompt_tokens(
                        payload, ectx.vocab, ectx.chat_params, formatted_prompt);

                llama_neuron_probe_config pcfg = payload.contains("probe")
                    ? server_lab_parse_probe_config(payload["probe"])
                    : server_lab_parse_probe_config(payload);
                pcfg.enabled = true;

                const int32_t logits_top_k = std::clamp(payload.value("logits_top_k", 10), 1, 64);
                const int64_t timeout_ms   = std::clamp<int64_t>(payload.value("timeout_ms", 30000), 500, 300000);
                const bool    has_inline   = payload.contains("interventions") || payload.contains("directions");
                const bool    auto_restore = payload.value("auto_restore", true);
                const bool    use_scratch  = can_use_scratch_context(ectx, payload, tokens.size(), 0);

                lab_raii_restore_guard guard(ectx, has_inline && auto_restore, /*clear_live_slots=*/!use_scratch || (has_inline && !auto_restore));
                if (has_inline) {
                    apply_inline_overrides(ectx, payload, arch.n_embd);
                }

                const int64_t deadline = now_ms() + timeout_ms;
                const lab_run_output run = run_single_lab_pass(
                        ectx, tokens, pcfg, logits_top_k,
                        /*max_tokens=*/0, /*temp=*/0.0f, /*top_k=*/1, /*seed=*/0,
                        /*degeneracy_guard=*/false, deadline, use_scratch);

                json tok_list = json::array();
                for (llama_token id : tokens) {
                    tok_list.push_back({{"id", id}, {"token", token_piece_safe(ectx.vocab, id)}});
                }
                json top_k_json = json::array();
                for (const auto & tp : run.prompt_top_k) {
                    top_k_json.push_back({
                        {"id",    tp.id},
                        {"token", token_piece_safe(ectx.vocab, tp.id)},
                        {"logit", tp.logit},
                        {"prob",  tp.prob},
                    });
                }
                json acts = json::array();
                for (const auto & a : run.probe.activations) {
                    acts.push_back(serialize_activation_stats(a));
                }

                res.ok = true;
                res.body = {
                    {"lab_epoch",          ectx.state->epoch},
                    {"n_prompt_tokens",    tokens.size()},
                    {"tokens",             tok_list},
                    {"prefill_ms",         run.prefill_ms},
                    {"stop_reason",        run.stop_reason},
                    {"nan_detected",       run.nan_detected},
                    {"final_entropy",      run.prompt_entropy},
                    {"final_logits_top_k", top_k_json},
                    {"activations",        acts},
                    {"logit_lens",         serialize_logit_lens(run.logit_lens, ectx.vocab)},
                    {"moe_routing",        serialize_moe_routing(run.probe.moe_routing)},
                };
                return res;
            }

            case SERVER_LAB_OP_COMPARE: {
                std::string formatted_prompt;
                const llama_tokens tokens = resolve_prompt_tokens(
                        payload, ectx.vocab, ectx.chat_params, formatted_prompt);

                const int32_t max_tokens       = std::clamp(payload.value("max_tokens", 64), 0, 1024);
                const float   temperature      = std::max(0.0f, payload.value("temperature", 0.0f));
                const int32_t sampling_top_k   = std::clamp(payload.value("top_k", 40), 1, 256);
                const uint32_t seed            = payload.value("seed", 42u);
                const int32_t logits_top_k     = std::clamp(payload.value("logits_top_k", 10), 1, 64);
                const int32_t diff_top_k       = std::clamp(payload.value("diff_top_k", 10), 1, 64);
                const bool    degeneracy_guard = payload.value("degeneracy_guard", true);
                const int64_t timeout_ms       = std::clamp<int64_t>(payload.value("timeout_ms", 60000), 1000, 600000);
                const bool    auto_restore     = payload.value("auto_restore", true);
                const std::string baseline_mode = payload.value("baseline_mode", "clean");

                llama_neuron_probe_config pcfg;
                if (payload.contains("probe") && payload["probe"].is_object()) {
                    pcfg = server_lab_parse_probe_config(payload["probe"]);
                } else {
                    pcfg.enabled = false;
                }

                const bool use_scratch = can_use_scratch_context(ectx, payload, tokens.size(), max_tokens);
                lab_raii_restore_guard guard(ectx, auto_restore, /*clear_live_slots=*/!use_scratch || !auto_restore);
                const int64_t deadline = now_ms() + timeout_ms;

                // 1. Baseline run
                if (baseline_mode == "clean") {
                    (void) llama_lab_clear_interventions(ectx.model);
                    (void) llama_model_set_residual_proj_scale(ectx.model, 0.0f);
                }
                const lab_run_output base_run = run_single_lab_pass(
                        ectx, tokens, pcfg, logits_top_k, max_tokens, temperature,
                        sampling_top_k, seed, degeneracy_guard, deadline, use_scratch);

                // 2. Candidate ablated run
                if (payload.contains("candidate") && payload["candidate"].is_object()) {
                    apply_inline_overrides(ectx, payload["candidate"], arch.n_embd);
                } else {
                    apply_inline_overrides(ectx, payload, arch.n_embd);
                }
                const lab_run_output abl_run = run_single_lab_pass(
                        ectx, tokens, pcfg, logits_top_k, max_tokens, temperature,
                        sampling_top_k, seed, degeneracy_guard, deadline, use_scratch);

                // 3. Quantitative diff
                json diff_json = json::object();
                if (!base_run.prompt_logits.empty() && !abl_run.prompt_logits.empty() &&
                    !base_run.nan_detected && !abl_run.nan_detected) {
                    const auto dd = llama_lab_compute_distribution_diff(
                            base_run.prompt_logits.data(), abl_run.prompt_logits.data(),
                            arch.n_vocab, diff_top_k);

                    auto ser_shifts = [&](const std::vector<llama_lab_logit_shift> & list) {
                        json arr = json::array();
                        for (const auto & s : list) {
                            arr.push_back({
                                {"id",          s.id},
                                {"token",       token_piece_safe(ectx.vocab, s.id)},
                                {"logit_base",  s.logit_base},
                                {"logit_abl",   s.logit_abl},
                                {"delta_logit", s.delta_logit},
                                {"prob_base",   s.prob_base},
                                {"prob_abl",    s.prob_abl},
                                {"delta_prob",  s.delta_prob},
                            });
                        }
                        return arr;
                    };

                    diff_json["distribution"] = {
                        {"kl_base_to_abl", dd.kl_base_to_abl},
                        {"kl_abl_to_base", dd.kl_abl_to_base},
                        {"js_divergence",  dd.js_divergence},
                        {"l1_prob_shift",  dd.l1_prob_shift},
                        {"entropy_base",   dd.entropy_base},
                        {"entropy_abl",    dd.entropy_abl},
                        {"top1_flipped",   dd.top1_flipped},
                        {"top1_base",      {{"id", dd.top1_base_id}, {"token", token_piece_safe(ectx.vocab, dd.top1_base_id)}}},
                        {"top1_abl",       {{"id", dd.top1_abl_id},  {"token", token_piece_safe(ectx.vocab, dd.top1_abl_id)}}},
                        {"top_promoted",   ser_shifts(dd.top_promoted)},
                        {"top_suppressed", ser_shifts(dd.top_suppressed)},
                    };
                }

                // Per-layer residual stream drift
                if (!base_run.probe.residual_vectors.empty() && !abl_run.probe.residual_vectors.empty()) {
                    std::map<int32_t, const std::vector<float> *> base_map;
                    for (const auto & kv : base_run.probe.residual_vectors) {
                        base_map[kv.first] = &kv.second;
                    }
                    json drift_arr = json::array();
                    for (const auto & kv : abl_run.probe.residual_vectors) {
                        auto it = base_map.find(kv.first);
                        if (it != base_map.end() && it->second->size() == kv.second.size()) {
                            const auto dr = llama_lab_compute_vector_drift(
                                    it->second->data(), kv.second.data(), (int32_t) kv.second.size());
                            drift_arr.push_back({
                                {"layer",       kv.first},
                                {"l2_distance", dr.l2_distance},
                                {"relative_l2", dr.relative_l2},
                                {"cosine_sim",  dr.cosine_sim},
                            });
                        }
                    }
                    diff_json["residual_drift"] = drift_arr;
                }

                // Per-layer MoE routing diff
                if (!base_run.probe.moe_routing.empty() && !abl_run.probe.moe_routing.empty()) {
                    std::map<int32_t, const llama_moe_router_layer *> base_mr;
                    for (const auto & r : base_run.probe.moe_routing) {
                        base_mr[r.layer] = &r;
                    }
                    json mr_diff = json::array();
                    for (const auto & r : abl_run.probe.moe_routing) {
                        auto it = base_mr.find(r.layer);
                        if (it == base_mr.end()) continue;
                        std::set<int32_t> sa(it->second->selected_experts.begin(), it->second->selected_experts.end());
                        std::set<int32_t> sb(r.selected_experts.begin(), r.selected_experts.end());
                        int32_t inter = 0;
                        for (int32_t e : sa) {
                            if (sb.count(e)) inter++;
                        }
                        const int32_t uni = (int32_t) (sa.size() + sb.size()) - inter;
                        const float jaccard = uni > 0 ? (float) inter / (float) uni : 1.0f;
                        mr_diff.push_back({
                            {"layer",            r.layer},
                            {"jaccard_overlap",  jaccard},
                            {"expert_flip_rate", 1.0f - jaccard},
                            {"baseline_experts", it->second->selected_experts},
                            {"ablated_experts",  r.selected_experts},
                        });
                    }
                    diff_json["moe_routing_diff"] = mr_diff;
                }

                // Behavioral sequence diff
                int32_t first_div = -1;
                const size_t min_len = std::min(base_run.generated_tokens.size(), abl_run.generated_tokens.size());
                for (size_t i = 0; i < min_len; ++i) {
                    if (base_run.generated_tokens[i] != abl_run.generated_tokens[i]) {
                        first_div = (int32_t) i;
                        break;
                    }
                }
                if (first_div < 0 && base_run.generated_tokens.size() != abl_run.generated_tokens.size()) {
                    first_div = (int32_t) min_len;
                }
                diff_json["behavior"] = {
                    {"exact_match",               first_div < 0 && base_run.generated_tokens.size() == abl_run.generated_tokens.size()},
                    {"first_divergent_token_idx", first_div},
                    {"baseline_n_tokens",         base_run.generated_tokens.size()},
                    {"ablated_n_tokens",          abl_run.generated_tokens.size()},
                    {"ablated_degeneracy",        abl_run.degeneracy_triggered},
                    {"ablated_nan",               abl_run.nan_detected},
                };

                res.ok = true;
                res.body = {
                    {"lab_epoch",    ectx.state->epoch},
                    {"auto_restore", auto_restore},
                    {"baseline",     serialize_run_summary(base_run, ectx.vocab, pcfg.enabled)},
                    {"ablated",      serialize_run_summary(abl_run,  ectx.vocab, pcfg.enabled)},
                    {"diff",         diff_json},
                };
                return res;
            }

            case SERVER_LAB_OP_SWEEP: {
                if (!payload.contains("trials") || !payload["trials"].is_array() || payload["trials"].empty()) {
                    throw std::invalid_argument("Sweep requires a non-empty 'trials' array");
                }

                std::string formatted_prompt;
                const llama_tokens tokens = resolve_prompt_tokens(
                        payload, ectx.vocab, ectx.chat_params, formatted_prompt);

                const int32_t max_tokens       = std::clamp(payload.value("max_tokens", 0), 0, 256);
                const float   temperature      = std::max(0.0f, payload.value("temperature", 0.0f));
                const uint32_t seed            = payload.value("seed", 42u);
                const int32_t logits_top_k     = std::clamp(payload.value("logits_top_k", 5), 1, 32);
                const int64_t timeout_ms       = std::clamp<int64_t>(payload.value("timeout_ms", 120000), 1000, 600000);
                const bool    degeneracy_guard = payload.value("degeneracy_guard", true);

                // Optional target token tracking (classic causal tracing metric)
                llama_token target_tok = -1;
                if (payload.contains("target_token_id") && payload["target_token_id"].is_number_integer()) {
                    target_tok = payload["target_token_id"].get<llama_token>();
                } else if (payload.contains("target_text") && payload["target_text"].is_string()) {
                    const auto tks = common_tokenize(ectx.vocab, payload["target_text"].get<std::string>(), false, true);
                    if (!tks.empty()) {
                        target_tok = tks[0];
                    }
                }

                const bool use_scratch = can_use_scratch_context(ectx, payload, tokens.size(), max_tokens);
                lab_raii_restore_guard guard(ectx, /*enabled=*/true, /*clear_live_slots=*/!use_scratch);
                const int64_t deadline = now_ms() + timeout_ms;
                const llama_neuron_probe_config no_probe;

                // Clean baseline pass
                (void) llama_lab_clear_interventions(ectx.model);
                (void) llama_model_set_residual_proj_scale(ectx.model, 0.0f);
                const lab_run_output base_run = run_single_lab_pass(
                        ectx, tokens, no_probe, logits_top_k, max_tokens, temperature,
                        40, seed, degeneracy_guard, deadline, use_scratch);

                if (target_tok < 0 && !base_run.prompt_top_k.empty()) {
                    target_tok = base_run.prompt_top_k[0].id;
                }

                const float base_target_logit = (target_tok >= 0 && target_tok < arch.n_vocab && !base_run.prompt_logits.empty())
                    ? base_run.prompt_logits[(size_t) target_tok]
                    : 0.0f;

                json results = json::array();
                bool truncated_early = false;

                for (size_t ti = 0; ti < payload["trials"].size(); ++ti) {
                    if (is_aborted(ectx.abort_flag, deadline)) {
                        truncated_early = true;
                        break;
                    }
                    const auto & tr = payload["trials"][ti];
                    const std::string label = tr.value("label", "trial_" + std::to_string(ti));

                    // Start each trial from clean unablated state
                    (void) llama_lab_clear_interventions(ectx.model);
                    (void) llama_model_set_residual_proj_scale(ectx.model, 0.0f);

                    try {
                        apply_inline_overrides(ectx, tr, arch.n_embd);
                        const lab_run_output run = run_single_lab_pass(
                                ectx, tokens, no_probe, logits_top_k, max_tokens, temperature,
                                40, seed, degeneracy_guard, deadline, use_scratch);

                        json row = {
                            {"index",                ti},
                            {"label",                label},
                            {"ok",                   true},
                            {"stop_reason",          run.stop_reason},
                            {"nan_detected",         run.nan_detected},
                            {"degeneracy_triggered", run.degeneracy_triggered},
                            {"prefill_ms",           run.prefill_ms},
                            {"decode_ms",            run.decode_ms},
                        };
                        if (max_tokens > 0) {
                            row["text"] = run.generated_text;
                        }
                        if (!base_run.prompt_logits.empty() && !run.prompt_logits.empty() &&
                            !base_run.nan_detected && !run.nan_detected) {
                            const auto dd = llama_lab_compute_distribution_diff(
                                    base_run.prompt_logits.data(), run.prompt_logits.data(), arch.n_vocab, 3);
                            row["kl_base_to_abl"] = dd.kl_base_to_abl;
                            row["js_divergence"]  = dd.js_divergence;
                            row["l1_prob_shift"]  = dd.l1_prob_shift;
                            row["entropy_delta"]  = dd.entropy_abl - dd.entropy_base;
                            row["top1_flipped"]   = dd.top1_flipped;
                            row["top1_token"]     = token_piece_safe(ectx.vocab, dd.top1_abl_id);
                            if (target_tok >= 0 && target_tok < arch.n_vocab) {
                                row["target_logit_delta"] = run.prompt_logits[(size_t) target_tok] - base_target_logit;
                            }
                        }
                        results.push_back(std::move(row));
                    } catch (const std::exception & e) {
                        results.push_back({
                            {"index", ti},
                            {"label", label},
                            {"ok",    false},
                            {"error", e.what()},
                        });
                    }
                }

                // Rank indices by descending KL divergence for quick agent inspection
                std::vector<std::pair<float, size_t>> ranked;
                for (size_t i = 0; i < results.size(); ++i) {
                    if (results[i].contains("kl_base_to_abl")) {
                        ranked.emplace_back(results[i]["kl_base_to_abl"].get<float>(), i);
                    }
                }
                std::sort(ranked.begin(), ranked.end(), [](const auto & a, const auto & b) {
                    return a.first > b.first;
                });
                json ranking = json::array();
                for (const auto & kv : ranked) {
                    ranking.push_back({
                        {"index",          kv.second},
                        {"label",          results[kv.second]["label"]},
                        {"kl_base_to_abl", kv.first},
                    });
                }

                res.ok = true;
                res.body = {
                    {"lab_epoch",       ectx.state->epoch},
                    {"truncated_early", truncated_early},
                    {"target_token",    {{"id", target_tok}, {"token", token_piece_safe(ectx.vocab, target_tok)}, {"baseline_logit", base_target_logit}}},
                    {"baseline",        serialize_run_summary(base_run, ectx.vocab, false)},
                    {"trials",          results},
                    {"ranked_by_kl",    ranking},
                };
                return res;
            }

            case SERVER_LAB_OP_RESET: {
                const bool unload_directions = payload.is_object() && payload.value("unload_directions", false);

                (void) llama_lab_clear_interventions(ectx.model);
                llama_lab_clear_probe(ectx.ctx);

                if (unload_directions) {
                    (void) llama_model_load_residual_proj(ectx.model, "", 0.0f);
                    ectx.state->directions_source = "none";
                    ectx.state->live_directions_specs.clear();
                    ectx.state->live_directions_scale = 0.0f;
                    if (ectx.loaded_rp_path) ectx.loaded_rp_path->clear();
                } else {
                    (void) llama_model_set_residual_proj_scale(ectx.model, 0.0f);
                    ectx.state->live_directions_scale = 0.0f;
                }

                if (ectx.clear_all_slots) {
                    ectx.clear_all_slots();
                }
                common_context_seq_rm(ectx.ctx, -1, -1, -1);

                if (ectx.abort_flag) {
                    ectx.abort_flag->store(false, std::memory_order_release);
                }
                ectx.state->epoch++;

                res.ok = true;
                res.body = {
                    {"ok",                true},
                    {"lab_epoch",         ectx.state->epoch},
                    {"unload_directions", unload_directions},
                    {"cleared_slots",     ectx.n_slots_total},
                };
                return res;
            }
        }
    } catch (const std::invalid_argument & e) {
        res.ok = false;
        res.http_status = 400;
        res.error_msg = e.what();
        return res;
    } catch (const nlohmann::json::exception & e) {
        res.ok = false;
        res.http_status = 400;
        res.error_msg = std::string("Invalid JSON: ") + e.what();
        return res;
    } catch (const std::exception & e) {
        res.ok = false;
        res.http_status = 500;
        res.error_msg = e.what();
        return res;
    }

    res.ok = false;
    res.http_status = 400;
    res.error_msg = "Unsupported lab operation";
    return res;
}
