#pragma once

#include "neuron_capture.h"

#include <algorithm>
#include <cmath>
#include <map>
#include <stdexcept>
#include <string>

namespace mobiinfer::lab {

struct Edit {
    int layer;
    int slot; // -1 for dense/shared. Routed slots only refer to the last prompt row.
    int index;
    float gain;
};

struct Hit {
    float before;
    float after;
    int expert;
};

struct Result {
    std::vector<Hit> hits;
    std::map<int, std::vector<float>> layers;
    std::vector<float> probabilities;
    std::string continuation;
    int generated = 0;
};

inline std::vector<llama_token> tokenize(const llama_model * model, const std::string & prompt) {
    if (prompt.empty() || prompt.size() > 4096) {
        throw std::runtime_error("prompt");
    }
    std::vector<llama_token> tokens(64);
    int n = llama_tokenize(llama_model_get_vocab(model), prompt.data(), prompt.size(),
                           tokens.data(), tokens.size(), true, false);
    if (n <= 0 || n > 64) {
        throw std::runtime_error("prompt");
    }
    tokens.resize(n);
    return tokens;
}

inline std::string piece(const llama_vocab * vocab, llama_token id) {
    char bytes[256];
    const int n = llama_token_to_piece(vocab, id, bytes, sizeof(bytes), 0, true);
    if (n >= 0) return std::string(bytes, n);
    std::string large(-n, '\0');
    if (llama_token_to_piece(vocab, id, large.data(), large.size(), 0, true) != -n) {
        throw std::runtime_error("decode");
    }
    return large;
}

// One pass, one private context. Both arms stop at exactly the same graph nodes,
// so merely observing an intermediate cannot explain a difference between arms.
class Pass {
public:
    Pass(const std::vector<Edit> & edits, bool apply) : edits(edits), apply(apply) {
        if (edits.size() > 8) throw std::runtime_error("edit");
        for (size_t i = 0; i < edits.size(); ++i) {
            const auto & e = edits[i];
            if (e.layer < 0 || e.slot < -1 || e.index < 0 ||
                (e.gain != 0 && e.gain != 0.5f && e.gain != -1 && e.gain != 2)) {
                throw std::runtime_error("edit");
            }
            for (size_t j = 0; j < i; ++j) {
                const auto & other = edits[j];
                if (e.layer == other.layer && e.slot == other.slot && e.index == other.index) {
                    throw std::runtime_error("edit");
                }
            }
        }
        result.hits.resize(edits.size());
    }

    Result run(llama_context * owner, std::vector<llama_token> tokens, NeuronCapture * inspect = nullptr) {
        if (tokens.empty() || tokens.size() > 64) throw std::runtime_error("prompt");
        capture = inspect;
        auto params = llama_context_default_params();
        params.n_ctx = 128;
        params.n_batch = params.n_ubatch = 64;
        params.n_threads = params.n_threads_batch = 4;
        params.kv_paged_explicit = true;
        params.kv_paged = false;
        params.cb_eval = evaluate;
        params.cb_eval_user_data = this;
        llama_with_scratch_context(owner, params, [&](llama_context * ctx) { decode(ctx, tokens); });
        return std::move(result);
    }

private:
    void decode(llama_context * ctx, std::vector<llama_token> & tokens) {
        // A small streamed expert bank may need several prompt batches.
        // Only the final batch may collect rows or apply edits.
        const size_t batch = llama_n_ubatch(ctx);
        if (!batch) throw std::runtime_error("context");
        for (size_t start = 0; start < tokens.size(); start += batch) {
            const size_t n = std::min(batch, tokens.size() - start);
            prompt = start + n == tokens.size();
            if (llama_decode(ctx, llama_batch_get_one(tokens.data() + start, n)) != 0 || failed) {
                throw std::runtime_error("decode");
            }
        }
        prompt = false;
        if (capture) return;
        if (matched != (1u << edits.size()) - 1) throw std::runtime_error("missing");

        const auto * vocab = llama_model_get_vocab(llama_get_model(ctx));
        const int count = llama_vocab_n_tokens(vocab);
        // No sampling or chat template. Continue greedily without further edits.
        for (int step = 0; step < 8; ++step) {
            const float * logits = llama_get_logits_ith(ctx, -1);
            if (!logits || count <= 0) throw std::runtime_error("decode");
            llama_token id = std::max_element(logits, logits + count) - logits;
            if (!std::isfinite(logits[id])) throw std::runtime_error("numeric");
            if (step == 0) {
                double sum = 0;
                result.probabilities.resize(count);
                for (int i = 0; i < count; ++i) {
                    const float p = std::exp(logits[i] - logits[id]);
                    result.probabilities[i] = p;
                    sum += p;
                }
                if (!std::isfinite(sum)) throw std::runtime_error("numeric");
                for (float & p : result.probabilities) p /= sum;
            }
            if (llama_vocab_is_eog(vocab, id)) break;
            result.continuation += piece(vocab, id);
            ++result.generated;
            if (step < 7 && llama_decode(ctx, llama_batch_get_one(&id, 1)) != 0) {
                throw std::runtime_error("decode");
            }
        }
    }

    static int layer_for(std::string_view name, std::string_view prefix) {
        if (name.substr(0, prefix.size()) != prefix) return -1;
        int layer = -1;
        const auto end = name.data() + name.size();
        const auto parsed = std::from_chars(name.data() + prefix.size(), end, layer);
        return parsed.ec == std::errc{} && parsed.ptr == end ? layer : -1;
    }

    static bool evaluate(ggml_tensor * t, bool ask, void * user) noexcept {
        auto & pass = *static_cast<Pass *>(user);
        if (!pass.prompt || pass.failed) return !ask;
        try {
            if (pass.capture) {
                if (ask) return pass.capture->wants(*t);
                pass.capture->read(*t);
                return true;
            }
            const int output = layer_for(t->name, "l_out-");
            if (output >= 0 && t->type == GGML_TYPE_F32 && t->nb[0] == sizeof(float) &&
                    t->ne[0] > 0 && t->ne[0] <= 32768 && t->ne[1] > 0 && t->ne[2] == 1 && t->ne[3] == 1) {
                if (ask) return pass.layer_floats + t->ne[0] <= 1024 * 1024;
                auto & row = pass.result.layers[output];
                row.resize(t->ne[0]);
                pass.layer_floats += row.size();
                ggml_backend_tensor_get(t, row.data(), (t->ne[1] - 1) * t->nb[1], row.size() * sizeof(float));
                return true;
            }
            const int router = layer_for(t->name, "ffn_moe_topk-");
            const auto source = NeuronCapture::identify(*t);
            for (size_t i = 0; i < pass.edits.size(); ++i) {
                const auto & e = pass.edits[i];
                if (router == e.layer && e.slot >= 0 && t->type == GGML_TYPE_I32 &&
                        e.slot < t->ne[0] && t->ne[1] > 0 && t->ne[2] == 1 && t->ne[3] == 1) {
                    if (ask) return true;
                    int32_t expert;
                    ggml_backend_tensor_get(t, &expert, (t->ne[1] - 1) * t->nb[1] + e.slot * t->nb[0], sizeof(expert));
                    pass.result.hits[i].expert = expert;
                    pass.routed |= 1u << i;
                }
                if (!source || source->layer != e.layer || source->routed != (e.slot >= 0)) continue;
                if (ask) return true;
                if (e.index >= t->ne[0] || e.slot >= t->ne[1] || (pass.matched & (1u << i)) ||
                    (source->routed && !(pass.routed & (1u << i)))) {
                    pass.failed = true;
                    continue;
                }
                const size_t row = source->routed ? (t->ne[2] - 1) * t->nb[2] + e.slot * t->nb[1]
                                                  : (t->ne[1] - 1) * t->nb[1];
                const size_t offset = row + e.index * t->nb[0];
                auto & hit = pass.result.hits[i];
                const float gain = pass.apply ? e.gain : 1.0f;
                if (t->type == GGML_TYPE_F32) {
                    ggml_backend_tensor_get(t, &hit.before, offset, sizeof(float));
                    hit.after = hit.before * gain;
                    if (!std::isfinite(hit.after)) throw std::runtime_error("numeric");
                    if (pass.apply) ggml_backend_tensor_set(t, &hit.after, offset, sizeof(float));
                } else {
                    ggml_fp16_t half;
                    ggml_backend_tensor_get(t, &half, offset, sizeof(half));
                    hit.before = ggml_fp16_to_fp32(half);
                    half = ggml_fp32_to_fp16(hit.before * gain);
                    hit.after = ggml_fp16_to_fp32(half);
                    if (!std::isfinite(hit.after)) throw std::runtime_error("numeric");
                    if (pass.apply) ggml_backend_tensor_set(t, &half, offset, sizeof(half));
                }
                pass.matched |= 1u << i;
            }
            return !ask;
        } catch (...) {
            pass.failed = true;
            return !ask;
        }
    }

    std::vector<Edit> edits;
    bool apply;
    bool prompt = false;
    bool failed = false;
    uint32_t matched = 0;
    uint32_t routed = 0;
    int64_t layer_floats = 0;
    NeuronCapture * capture = nullptr;
    Result result;
};

inline std::vector<float> inspect(llama_context * owner, const std::vector<llama_token> & tokens) {
    NeuronCapture snapshot(0);
    snapshot.arm(true);
    snapshot.begin();
    Pass({}, false).run(owner, tokens, &snapshot);
    snapshot.end(true);
    auto values = snapshot.take();
    if (!values || values->empty()) throw std::runtime_error("missing");
    return std::move(*values);
}

} // namespace mobiinfer::lab
