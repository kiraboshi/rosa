#include "llama-neuron-lab.h"

#include "llama-impl.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <limits>
#include <map>
#include <numeric>
#include <stdexcept>
#include <string>
#include <vector>

const char * llama_lab_site_name(llama_lab_site site) {
    switch (site) {
        case LLAMA_LAB_SITE_RESIDUAL_POST_ATTN: return "residual_post_attn";
        case LLAMA_LAB_SITE_RESIDUAL_POST_FFN:  return "residual_post_ffn";
        case LLAMA_LAB_SITE_ATTN_OUT:           return "attn_out";
        case LLAMA_LAB_SITE_FFN_OUT:            return "ffn_out";
        case LLAMA_LAB_SITE_FFN_HIDDEN:         return "ffn_hidden";
        default:                                return "unknown";
    }
}

bool llama_lab_site_from_name(const std::string & name, llama_lab_site & out) {
    if (name == "residual_post_attn" || name == "post_attn" || name == "ffn_inp") {
        out = LLAMA_LAB_SITE_RESIDUAL_POST_ATTN;
        return true;
    }
    if (name == "residual_post_ffn" || name == "residual" || name == "post_ffn" || name == "l_out") {
        out = LLAMA_LAB_SITE_RESIDUAL_POST_FFN;
        return true;
    }
    if (name == "attn_out" || name == "attn") {
        out = LLAMA_LAB_SITE_ATTN_OUT;
        return true;
    }
    if (name == "ffn_out" || name == "ffn" || name == "mlp_out") {
        out = LLAMA_LAB_SITE_FFN_OUT;
        return true;
    }
    if (name == "ffn_hidden" || name == "mlp_hidden" || name == "neurons") {
        out = LLAMA_LAB_SITE_FFN_HIDDEN;
        return true;
    }
    return false;
}

const char * llama_lab_op_name(llama_lab_op op) {
    switch (op) {
        case LLAMA_LAB_OP_ZERO:  return "zero";
        case LLAMA_LAB_OP_SCALE: return "scale";
        case LLAMA_LAB_OP_CLAMP: return "clamp";
        case LLAMA_LAB_OP_ADD:   return "add";
        default:                 return "unknown";
    }
}

bool llama_lab_op_from_name(const std::string & name, llama_lab_op & out) {
    if (name == "zero" || name == "ablate") {
        out = LLAMA_LAB_OP_ZERO;
        return true;
    }
    if (name == "scale" || name == "multiply" || name == "mul") {
        out = LLAMA_LAB_OP_SCALE;
        return true;
    }
    if (name == "clamp" || name == "set" || name == "mean_ablate") {
        out = LLAMA_LAB_OP_CLAMP;
        return true;
    }
    if (name == "add" || name == "steer" || name == "bias") {
        out = LLAMA_LAB_OP_ADD;
        return true;
    }
    return false;
}

const char * llama_lab_moe_op_name(llama_lab_moe_op op) {
    switch (op) {
        case LLAMA_LAB_MOE_DISABLE:      return "disable";
        case LLAMA_LAB_MOE_FORCE:        return "force";
        case LLAMA_LAB_MOE_BIAS:         return "bias";
        case LLAMA_LAB_MOE_SCALE_WEIGHT: return "scale_weight";
        default:                         return "unknown";
    }
}

bool llama_lab_moe_op_from_name(const std::string & name, llama_lab_moe_op & out) {
    if (name == "disable" || name == "ablate" || name == "zero") {
        out = LLAMA_LAB_MOE_DISABLE;
        return true;
    }
    if (name == "force" || name == "pin") {
        out = LLAMA_LAB_MOE_FORCE;
        return true;
    }
    if (name == "bias" || name == "router_bias") {
        out = LLAMA_LAB_MOE_BIAS;
        return true;
    }
    if (name == "scale_weight" || name == "scale") {
        out = LLAMA_LAB_MOE_SCALE_WEIGHT;
        return true;
    }
    return false;
}

bool llama_neuron_probe_config::wants_layer(int32_t il, int32_t n_layer) const {
    if (!enabled || il < 0 || il >= n_layer) {
        return false;
    }
    if (layers.empty()) {
        return true;
    }
    return std::find(layers.begin(), layers.end(), il) != layers.end();
}

llama_neuron_lab::llama_neuron_lab() = default;

llama_neuron_lab::~llama_neuron_lab() {
    clear();
}

void llama_neuron_lab::clear() {
    for (auto * buf : bufs_) {
        if (buf) {
            ggml_backend_buffer_free(buf);
        }
    }
    bufs_.clear();
    for (auto * ctx : ctxs_) {
        if (ctx) {
            ggml_free(ctx);
        }
    }
    ctxs_.clear();
    layers_.clear();
    spec_            = {};
    active_          = false;
    n_layers_active_ = 0;
    total_bytes_     = 0;
}

namespace {

struct host_tensor_upload {
    int32_t            layer  = 0;
    int32_t            ne0    = 0;
    int32_t            ne1    = 1;
    std::string        name;
    std::vector<float> data;
    ggml_tensor **     target = nullptr;
};

struct host_site_state {
    bool               touched = false;
    int32_t            dim     = 0;
    std::vector<float> scale;
    std::vector<float> bias;
};

struct host_layer_state {
    host_site_state    sites[LLAMA_LAB_SITE_COUNT];
    bool               has_head_mask    = false;
    std::vector<float> head_mask;
    bool               has_router_bias  = false;
    std::vector<float> router_bias;
    bool               has_expert_scale = false;
    std::vector<float> expert_scale;
};

static bool all_equal(const std::vector<float> & v, float target) {
    for (float x : v) {
        if (x != target) {
            return false;
        }
    }
    return true;
}

} // namespace

bool llama_neuron_lab::compile(
        const llama_lab_intervention_spec & spec,
        int32_t                             n_layer,
        int32_t                             n_embd,
        const std::vector<int32_t> &        n_ff_per_layer,
        const std::vector<int32_t> &        n_head_per_layer,
        int32_t                             n_embd_head,
        int32_t                             n_expert,
        const std::function<ggml_backend_buffer_type_t(int32_t)> & select_buft) {
    clear();

    if (n_layer <= 0 || n_embd <= 0) {
        throw std::runtime_error("neuron-lab: invalid model dimensions");
    }
    if (spec.empty()) {
        return true;
    }

    std::vector<host_layer_state> host_layers((size_t) n_layer);

    auto dim_for_site = [&](int32_t il, llama_lab_site site) -> int32_t {
        if (site == LLAMA_LAB_SITE_FFN_HIDDEN) {
            if ((size_t) il < n_ff_per_layer.size() && n_ff_per_layer[(size_t) il] > 0) {
                return n_ff_per_layer[(size_t) il];
            }
            throw std::runtime_error(format("neuron-lab: layer %d has no dense/shared FFN hidden dimension", il));
        }
        return n_embd;
    };

    // 1. Fold neuron/channel affine rules per (layer, site).
    for (const auto & rule : spec.neurons) {
        if (rule.layer < 0 || rule.layer >= n_layer) {
            throw std::runtime_error(format("neuron-lab: neuron rule layer %d out of range [0, %d)", rule.layer, n_layer));
        }
        if ((int32_t) rule.site < 0 || (int32_t) rule.site >= LLAMA_LAB_SITE_COUNT) {
            throw std::runtime_error("neuron-lab: invalid neuron hook site");
        }
        if (!std::isfinite(rule.value)) {
            throw std::runtime_error("neuron-lab: non-finite neuron rule value");
        }
        if (!rule.values.empty() && rule.values.size() != rule.indices.size()) {
            throw std::runtime_error("neuron-lab: neuron rule values length must match indices length");
        }
        for (float v : rule.values) {
            if (!std::isfinite(v)) {
                throw std::runtime_error("neuron-lab: non-finite neuron rule per-index value");
            }
        }

        const int32_t dim = dim_for_site(rule.layer, rule.site);
        auto & st = host_layers[(size_t) rule.layer].sites[(size_t) rule.site];
        if (!st.touched) {
            st.touched = true;
            st.dim     = dim;
            st.scale.assign((size_t) dim, 1.0f);
            st.bias.assign((size_t) dim, 0.0f);
        }

        auto apply_idx = [&](int32_t idx, float val) {
            if (idx < 0 || idx >= dim) {
                throw std::runtime_error(format("neuron-lab: index %d out of range [0, %d) at layer %d site %s",
                        idx, dim, rule.layer, llama_lab_site_name(rule.site)));
            }
            const size_t u = (size_t) idx;
            switch (rule.op) {
                case LLAMA_LAB_OP_ZERO:
                    st.scale[u] = 0.0f;
                    st.bias[u]  = 0.0f;
                    break;
                case LLAMA_LAB_OP_SCALE:
                    st.scale[u] *= val;
                    st.bias[u]  *= val;
                    break;
                case LLAMA_LAB_OP_CLAMP:
                    st.scale[u] = 0.0f;
                    st.bias[u]  = val;
                    break;
                case LLAMA_LAB_OP_ADD:
                    st.bias[u] += val;
                    break;
            }
        };

        if (rule.indices.empty()) {
            for (int32_t i = 0; i < dim; ++i) {
                apply_idx(i, rule.value);
            }
        } else {
            for (size_t k = 0; k < rule.indices.size(); ++k) {
                const float v = rule.values.empty() ? rule.value : rule.values[k];
                apply_idx(rule.indices[k], v);
            }
        }
    }

    // 2. Fold attention head rules.
    for (const auto & rule : spec.heads) {
        if (rule.layer < 0 || rule.layer >= n_layer) {
            throw std::runtime_error(format("neuron-lab: head rule layer %d out of range [0, %d)", rule.layer, n_layer));
        }
        if (!std::isfinite(rule.scale)) {
            throw std::runtime_error("neuron-lab: non-finite head scale");
        }
        const int32_t n_head_l = ((size_t) rule.layer < n_head_per_layer.size())
            ? n_head_per_layer[(size_t) rule.layer]
            : 0;
        if (n_head_l <= 0 || n_embd_head <= 0) {
            throw std::runtime_error(format("neuron-lab: layer %d has no standard attention head geometry", rule.layer));
        }

        auto & hl = host_layers[(size_t) rule.layer];
        if (!hl.has_head_mask) {
            hl.has_head_mask = true;
            hl.head_mask.assign((size_t) n_head_l * (size_t) n_embd_head, 1.0f);
        }

        auto scale_head = [&](int32_t h) {
            if (h < 0 || h >= n_head_l) {
                throw std::runtime_error(format("neuron-lab: head %d out of range [0, %d) at layer %d",
                        h, n_head_l, rule.layer));
            }
            const size_t base = (size_t) h * (size_t) n_embd_head;
            for (int32_t d = 0; d < n_embd_head; ++d) {
                hl.head_mask[base + (size_t) d] *= rule.scale;
            }
        };

        if (rule.heads.empty()) {
            for (int32_t h = 0; h < n_head_l; ++h) {
                scale_head(h);
            }
        } else {
            for (int32_t h : rule.heads) {
                scale_head(h);
            }
        }
    }

    // 3. Fold MoE expert routing & weight scaling rules.
    for (const auto & rule : spec.experts) {
        if (rule.layer < 0 || rule.layer >= n_layer) {
            throw std::runtime_error(format("neuron-lab: MoE rule layer %d out of range [0, %d)", rule.layer, n_layer));
        }
        if (n_expert <= 0) {
            throw std::runtime_error("neuron-lab: MoE expert rules require an MoE model (n_expert > 0)");
        }
        if (!std::isfinite(rule.value)) {
            throw std::runtime_error("neuron-lab: non-finite MoE rule value");
        }

        auto & hl = host_layers[(size_t) rule.layer];
        auto apply_expert = [&](int32_t e) {
            if (e < 0 || e >= n_expert) {
                throw std::runtime_error(format("neuron-lab: expert %d out of range [0, %d) at layer %d",
                        e, n_expert, rule.layer));
            }
            const size_t u = (size_t) e;
            switch (rule.op) {
                case LLAMA_LAB_MOE_DISABLE:
                    if (!hl.has_router_bias) {
                        hl.has_router_bias = true;
                        hl.router_bias.assign((size_t) n_expert, 0.0f);
                    }
                    hl.router_bias[u] = -1e9f;
                    break;
                case LLAMA_LAB_MOE_FORCE:
                    if (!hl.has_router_bias) {
                        hl.has_router_bias = true;
                        hl.router_bias.assign((size_t) n_expert, 0.0f);
                    }
                    hl.router_bias[u] = 1e6f;
                    break;
                case LLAMA_LAB_MOE_BIAS:
                    if (!hl.has_router_bias) {
                        hl.has_router_bias = true;
                        hl.router_bias.assign((size_t) n_expert, 0.0f);
                    }
                    hl.router_bias[u] += rule.value;
                    break;
                case LLAMA_LAB_MOE_SCALE_WEIGHT:
                    if (!hl.has_expert_scale) {
                        hl.has_expert_scale = true;
                        hl.expert_scale.assign((size_t) n_expert, 1.0f);
                    }
                    hl.expert_scale[u] *= rule.value;
                    break;
            }
        };

        if (rule.experts.empty()) {
            for (int32_t e = 0; e < n_expert; ++e) {
                apply_expert(e);
            }
        } else {
            for (int32_t e : rule.experts) {
                apply_expert(e);
            }
        }
    }

    // 4. Collect only non-trivial tensors for backend upload.
    layers_.assign((size_t) n_layer, llama_lab_layer_tensors{});
    std::vector<host_tensor_upload> uploads;
    int32_t n_layers_active = 0;

    for (int32_t il = 0; il < n_layer; ++il) {
        auto & hl = host_layers[(size_t) il];
        auto & dl = layers_[(size_t) il];
        bool layer_has_any = false;

        for (int s = 0; s < LLAMA_LAB_SITE_COUNT; ++s) {
            auto & st = hl.sites[s];
            if (!st.touched) {
                continue;
            }
            const bool need_scale = !all_equal(st.scale, 1.0f);
            const bool need_bias  = !all_equal(st.bias,  0.0f);
            if (!need_scale && !need_bias) {
                continue;
            }
            dl.sites[s].dim = st.dim;
            layer_has_any = true;
            if (need_scale) {
                host_tensor_upload u;
                u.layer  = il;
                u.ne0    = st.dim;
                u.ne1    = 1;
                u.name   = format("nlab.L%d.%s.scale", il, llama_lab_site_name((llama_lab_site) s));
                u.data   = std::move(st.scale);
                u.target = &dl.sites[s].scale;
                uploads.push_back(std::move(u));
            }
            if (need_bias) {
                host_tensor_upload u;
                u.layer  = il;
                u.ne0    = st.dim;
                u.ne1    = 1;
                u.name   = format("nlab.L%d.%s.bias", il, llama_lab_site_name((llama_lab_site) s));
                u.data   = std::move(st.bias);
                u.target = &dl.sites[s].bias;
                uploads.push_back(std::move(u));
            }
        }

        if (hl.has_head_mask && !all_equal(hl.head_mask, 1.0f)) {
            layer_has_any = true;
            host_tensor_upload u;
            u.layer  = il;
            u.ne0    = (int32_t) hl.head_mask.size();
            u.ne1    = 1;
            u.name   = format("nlab.L%d.head_mask", il);
            u.data   = std::move(hl.head_mask);
            u.target = &dl.head_mask;
            uploads.push_back(std::move(u));
        }

        if (hl.has_router_bias && !all_equal(hl.router_bias, 0.0f)) {
            layer_has_any = true;
            host_tensor_upload u;
            u.layer  = il;
            u.ne0    = (int32_t) hl.router_bias.size();
            u.ne1    = 1;
            u.name   = format("nlab.L%d.moe_router_bias", il);
            u.data   = std::move(hl.router_bias);
            u.target = &dl.moe_router_bias;
            uploads.push_back(std::move(u));
        }

        if (hl.has_expert_scale && !all_equal(hl.expert_scale, 1.0f)) {
            layer_has_any = true;
            host_tensor_upload u;
            u.layer  = il;
            u.ne0    = 1;
            u.ne1    = (int32_t) hl.expert_scale.size();
            u.name   = format("nlab.L%d.moe_expert_scale", il);
            u.data   = std::move(hl.expert_scale);
            u.target = &dl.moe_expert_scale;
            uploads.push_back(std::move(u));
        }

        if (layer_has_any) {
            n_layers_active++;
        }
    }

    if (uploads.empty()) {
        layers_.clear();
        spec_ = spec;
        return true;
    }

    // Group uploads by backend buffer type.
    std::map<ggml_backend_buffer_type_t, std::vector<size_t>> by_buft;
    for (size_t i = 0; i < uploads.size(); ++i) {
        ggml_backend_buffer_type_t buft = select_buft(uploads[i].layer);
        if (!buft) {
            throw std::runtime_error("neuron-lab: select_buft returned null");
        }
        by_buft[buft].push_back(i);
    }

    size_t total_bytes = 0;
    for (const auto & kv : by_buft) {
        ggml_backend_buffer_type_t buft = kv.first;
        const auto & idxs = kv.second;

        ggml_init_params init_params = {
            /* .mem_size   = */ ggml_tensor_overhead() * idxs.size() + 4096u,
            /* .mem_buffer = */ nullptr,
            /* .no_alloc   = */ true,
        };
        ggml_context * ctx = ggml_init(init_params);
        if (!ctx) {
            throw std::runtime_error("neuron-lab: ggml_init failed");
        }
        ctxs_.push_back(ctx);

        for (size_t ui : idxs) {
            auto & u = uploads[ui];
            ggml_tensor * t = (u.ne1 > 1)
                ? ggml_new_tensor_2d(ctx, GGML_TYPE_F32, u.ne0, u.ne1)
                : ggml_new_tensor_1d(ctx, GGML_TYPE_F32, u.ne0);
            ggml_set_name(t, u.name.c_str());
            *(u.target) = t;
        }

        ggml_backend_buffer_t buf = ggml_backend_alloc_ctx_tensors_from_buft(ctx, buft);
        if (!buf) {
            throw std::runtime_error(format("neuron-lab: failed to allocate buffer on '%s'",
                    ggml_backend_buft_name(buft)));
        }
        ggml_backend_buffer_set_usage(buf, GGML_BACKEND_BUFFER_USAGE_WEIGHTS);
        bufs_.push_back(buf);
        total_bytes += ggml_backend_buffer_get_size(buf);

        for (size_t ui : idxs) {
            auto & u = uploads[ui];
            ggml_tensor * t = *(u.target);
            ggml_backend_tensor_set(t, u.data.data(), 0, ggml_nbytes(t));
        }
    }

    spec_            = spec;
    active_          = true;
    n_layers_active_ = n_layers_active;
    total_bytes_     = total_bytes;

    LLAMA_LOG_INFO("[neuron-lab] compiled interventions: active_layers=%d/%d tensors=%zu bufs=%zu bytes=%.2f KiB\n",
            n_layers_active_, n_layer, uploads.size(), bufs_.size(), (double) total_bytes_ / 1024.0);

    return true;
}

const llama_lab_layer_tensors * llama_neuron_lab::layer(int32_t il) const {
    if (!active_ || il < 0 || (size_t) il >= layers_.size()) {
        return nullptr;
    }
    return &layers_[(size_t) il];
}

struct ggml_tensor * llama_neuron_lab::apply_site(
        struct ggml_context * ctx0,
        struct ggml_tensor *  cur,
        int32_t               il,
        llama_lab_site        site) const {
    if (!active_ || !cur || (int32_t) site < 0 || (int32_t) site >= LLAMA_LAB_SITE_COUNT) {
        return cur;
    }
    const auto * lp = layer(il);
    if (!lp) {
        return cur;
    }
    const auto & st = lp->sites[(size_t) site];
    if ((!st.scale && !st.bias) || cur->ne[0] != st.dim) {
        return cur;
    }
    if (st.scale) {
        cur = ggml_mul(ctx0, cur, st.scale);
        ggml_format_name(cur, "nlab_%s_mul-%d", llama_lab_site_name(site), il);
    }
    if (st.bias) {
        cur = ggml_add(ctx0, cur, st.bias);
        ggml_format_name(cur, "nlab_%s_add-%d", llama_lab_site_name(site), il);
    }
    return cur;
}

struct ggml_tensor * llama_neuron_lab::apply_attn_heads(
        struct ggml_context * ctx0,
        struct ggml_tensor *  cur,
        int32_t               il) const {
    if (!active_ || !cur) {
        return cur;
    }
    const auto * lp = layer(il);
    if (!lp || !lp->head_mask || cur->ne[0] != lp->head_mask->ne[0]) {
        return cur;
    }
    cur = ggml_mul(ctx0, cur, lp->head_mask);
    ggml_format_name(cur, "nlab_head_mask-%d", il);
    return cur;
}

struct ggml_tensor * llama_neuron_lab::apply_moe_router_bias(
        struct ggml_context * ctx0,
        struct ggml_tensor *  selection_probs,
        int32_t               il) const {
    if (!active_ || !selection_probs) {
        return selection_probs;
    }
    const auto * lp = layer(il);
    if (!lp || !lp->moe_router_bias || selection_probs->ne[0] != lp->moe_router_bias->ne[0]) {
        return selection_probs;
    }
    ggml_tensor * out = ggml_add(ctx0, selection_probs, lp->moe_router_bias);
    ggml_format_name(out, "nlab_moe_router_bias-%d", il);
    return out;
}

struct ggml_tensor * llama_neuron_lab::apply_moe_expert_scale(
        struct ggml_context * ctx0,
        struct ggml_tensor *  weights,
        struct ggml_tensor *  selected_experts,
        int32_t               il) const {
    if (!active_ || !weights || !selected_experts) {
        return weights;
    }
    const auto * lp = layer(il);
    if (!lp || !lp->moe_expert_scale) {
        return weights;
    }
    // selected_experts: [n_expert_used, n_tokens] I32
    // moe_expert_scale: [1, n_expert] F32
    // ggml_get_rows -> [1, n_expert_used, n_tokens] F32 matching weights
    ggml_tensor * flat_ids = ggml_is_contiguous(selected_experts)
        ? ggml_reshape_1d(ctx0, selected_experts, selected_experts->ne[0] * selected_experts->ne[1])
        : ggml_reshape_1d(ctx0, ggml_cont(ctx0, selected_experts), selected_experts->ne[0] * selected_experts->ne[1]);
    ggml_tensor * gathered = ggml_get_rows(ctx0, lp->moe_expert_scale, flat_ids);
    ggml_tensor * scale_3d = ggml_reshape_3d(ctx0, gathered, 1, selected_experts->ne[0], selected_experts->ne[1]);
    ggml_tensor * out = ggml_mul(ctx0, weights, scale_3d);
    ggml_format_name(out, "nlab_moe_weight_scale-%d", il);
    return out;
}

//
// Mechanistic interpretability pure-math helpers
//

llama_neuron_activation_stats llama_lab_compute_activation_stats(
        int32_t        layer,
        llama_lab_site site,
        const float *  data,
        int32_t        dim,
        int32_t        top_k,
        bool           copy_raw,
        int32_t        raw_limit) {
    llama_neuron_activation_stats st;
    st.layer = layer;
    st.site  = site;
    st.dim   = dim;
    if (!data || dim <= 0) {
        return st;
    }

    double sum      = 0.0;
    double sum_sq   = 0.0;
    float  max_abs  = 0.0f;
    int32_t near_z  = 0;

    for (int32_t i = 0; i < dim; ++i) {
        const float v = data[i];
        const float av = std::fabs(v);
        sum    += (double) v;
        sum_sq += (double) v * (double) v;
        if (av > max_abs) {
            max_abs = av;
        }
        if (av < 1e-4f) {
            near_z++;
        }
    }

    const double mean = sum / (double) dim;
    const double var  = std::max(0.0, sum_sq / (double) dim - mean * mean);

    st.l2_norm            = (float) std::sqrt(sum_sq);
    st.rms                = (float) std::sqrt(sum_sq / (double) dim);
    st.mean               = (float) mean;
    st.std_dev            = (float) std::sqrt(var);
    st.max_abs            = max_abs;
    st.sparsity_near_zero = (float) near_z / (float) dim;

    const int32_t k = std::min(std::max(top_k, 0), dim);
    if (k > 0) {
        std::vector<int32_t> idxs((size_t) dim);
        std::iota(idxs.begin(), idxs.end(), 0);

        // top_abs
        std::partial_sort(idxs.begin(), idxs.begin() + k, idxs.end(), [&](int32_t a, int32_t b) {
            return std::fabs(data[a]) > std::fabs(data[b]);
        });
        st.top_abs.reserve((size_t) k);
        for (int32_t i = 0; i < k; ++i) {
            st.top_abs.emplace_back(idxs[(size_t) i], data[idxs[(size_t) i]]);
        }

        // top_pos
        std::partial_sort(idxs.begin(), idxs.begin() + k, idxs.end(), [&](int32_t a, int32_t b) {
            return data[a] > data[b];
        });
        st.top_pos.reserve((size_t) k);
        for (int32_t i = 0; i < k; ++i) {
            st.top_pos.emplace_back(idxs[(size_t) i], data[idxs[(size_t) i]]);
        }

        // top_neg
        std::partial_sort(idxs.begin(), idxs.begin() + k, idxs.end(), [&](int32_t a, int32_t b) {
            return data[a] < data[b];
        });
        st.top_neg.reserve((size_t) k);
        for (int32_t i = 0; i < k; ++i) {
            st.top_neg.emplace_back(idxs[(size_t) i], data[idxs[(size_t) i]]);
        }
    }

    if (copy_raw) {
        const int32_t n_copy = (raw_limit > 0 && raw_limit < dim) ? raw_limit : dim;
        st.raw.assign(data, data + n_copy);
    }

    return st;
}

static void compute_log_softmax_and_probs(
        const float *         logits,
        int32_t               n_vocab,
        std::vector<double> & probs,
        std::vector<double> & log_probs,
        double &              out_entropy) {
    probs.resize((size_t) n_vocab);
    log_probs.resize((size_t) n_vocab);
    if (n_vocab <= 0 || !logits) {
        out_entropy = 0.0;
        return;
    }

    double max_v = -std::numeric_limits<double>::infinity();
    for (int32_t i = 0; i < n_vocab; ++i) {
        if (std::isfinite(logits[i]) && (double) logits[i] > max_v) {
            max_v = (double) logits[i];
        }
    }
    if (!std::isfinite(max_v)) {
        const double uni = 1.0 / (double) n_vocab;
        const double l_uni = std::log(uni);
        std::fill(probs.begin(), probs.end(), uni);
        std::fill(log_probs.begin(), log_probs.end(), l_uni);
        out_entropy = -l_uni;
        return;
    }

    double sum_exp = 0.0;
    for (int32_t i = 0; i < n_vocab; ++i) {
        const double shifted = std::isfinite(logits[i]) ? ((double) logits[i] - max_v) : -1e9;
        const double e = std::exp(std::max(shifted, -80.0));
        probs[(size_t) i] = e;
        sum_exp += e;
    }
    const double log_z = max_v + std::log(std::max(sum_exp, 1e-300));
    double H = 0.0;
    for (int32_t i = 0; i < n_vocab; ++i) {
        const double p = probs[(size_t) i] / std::max(sum_exp, 1e-300);
        const double lp = (std::isfinite(logits[i]) ? (double) logits[i] : (max_v - 80.0)) - log_z;
        probs[(size_t) i]     = p;
        log_probs[(size_t) i] = lp;
        if (p > 1e-30) {
            H -= p * lp;
        }
    }
    out_entropy = H;
}

std::vector<llama_lab_token_prob> llama_lab_top_k_probs(
        const float * logits,
        int32_t       n_vocab,
        int32_t       top_k,
        float *       out_entropy) {
    std::vector<llama_lab_token_prob> out;
    if (!logits || n_vocab <= 0) {
        if (out_entropy) *out_entropy = 0.0f;
        return out;
    }

    std::vector<double> probs;
    std::vector<double> log_probs;
    double H = 0.0;
    compute_log_softmax_and_probs(logits, n_vocab, probs, log_probs, H);
    if (out_entropy) {
        *out_entropy = (float) H;
    }

    const int32_t k = std::min(std::max(top_k, 0), n_vocab);
    if (k == 0) {
        return out;
    }

    std::vector<int32_t> idxs((size_t) n_vocab);
    std::iota(idxs.begin(), idxs.end(), 0);
    std::partial_sort(idxs.begin(), idxs.begin() + k, idxs.end(), [&](int32_t a, int32_t b) {
        return logits[a] > logits[b];
    });

    out.reserve((size_t) k);
    for (int32_t i = 0; i < k; ++i) {
        const int32_t id = idxs[(size_t) i];
        out.push_back({ id, logits[id], (float) probs[(size_t) id] });
    }
    return out;
}

float llama_lab_kl_divergence_from_logits(
        const float * logits_p,
        const float * logits_q,
        int32_t       n_vocab) {
    if (!logits_p || !logits_q || n_vocab <= 0) {
        return 0.0f;
    }
    std::vector<double> p, log_p, q, log_q;
    double hp = 0.0, hq = 0.0;
    compute_log_softmax_and_probs(logits_p, n_vocab, p, log_p, hp);
    compute_log_softmax_and_probs(logits_q, n_vocab, q, log_q, hq);

    double kl = 0.0;
    for (int32_t i = 0; i < n_vocab; ++i) {
        const double pi = p[(size_t) i];
        if (pi > 1e-30) {
            kl += pi * (log_p[(size_t) i] - log_q[(size_t) i]);
        }
    }
    return (float) std::max(0.0, kl);
}

llama_lab_distribution_diff llama_lab_compute_distribution_diff(
        const float * logits_base,
        const float * logits_abl,
        int32_t       n_vocab,
        int32_t       top_k) {
    llama_lab_distribution_diff d;
    if (!logits_base || !logits_abl || n_vocab <= 0) {
        return d;
    }

    std::vector<double> p, log_p, q, log_q;
    double hp = 0.0, hq = 0.0;
    compute_log_softmax_and_probs(logits_base, n_vocab, p, log_p, hp);
    compute_log_softmax_and_probs(logits_abl,  n_vocab, q, log_q, hq);

    double kl_pq = 0.0;
    double kl_qp = 0.0;
    double js    = 0.0;
    double l1    = 0.0;

    int32_t top1_p = 0;
    int32_t top1_q = 0;

    for (int32_t i = 0; i < n_vocab; ++i) {
        const double pi = p[(size_t) i];
        const double qi = q[(size_t) i];
        if (logits_base[i] > logits_base[top1_p]) top1_p = i;
        if (logits_abl[i]  > logits_abl[top1_q])  top1_q = i;

        if (pi > 1e-30) {
            kl_pq += pi * (log_p[(size_t) i] - log_q[(size_t) i]);
        }
        if (qi > 1e-30) {
            kl_qp += qi * (log_q[(size_t) i] - log_p[(size_t) i]);
        }
        const double mi = 0.5 * (pi + qi);
        if (mi > 1e-30) {
            const double log_m = std::log(mi);
            if (pi > 1e-30) js += 0.5 * pi * (log_p[(size_t) i] - log_m);
            if (qi > 1e-30) js += 0.5 * qi * (log_q[(size_t) i] - log_m);
        }
        l1 += std::fabs(pi - qi);
    }

    d.kl_base_to_abl = (float) std::max(0.0, kl_pq);
    d.kl_abl_to_base = (float) std::max(0.0, kl_qp);
    d.js_divergence  = (float) std::max(0.0, js);
    d.l1_prob_shift  = (float) (0.5 * l1);
    d.entropy_base   = (float) hp;
    d.entropy_abl    = (float) hq;
    d.top1_base_id   = top1_p;
    d.top1_abl_id    = top1_q;
    d.top1_flipped   = (top1_p != top1_q);

    const int32_t k = std::min(std::max(top_k, 0), n_vocab);
    if (k > 0) {
        std::vector<int32_t> idxs((size_t) n_vocab);
        std::iota(idxs.begin(), idxs.end(), 0);

        auto make_shift = [&](int32_t id) -> llama_lab_logit_shift {
            return {
                id,
                logits_base[id],
                logits_abl[id],
                logits_abl[id] - logits_base[id],
                (float) p[(size_t) id],
                (float) q[(size_t) id],
                (float) (q[(size_t) id] - p[(size_t) id]),
            };
        };

        std::partial_sort(idxs.begin(), idxs.begin() + k, idxs.end(), [&](int32_t a, int32_t b) {
            return (logits_abl[a] - logits_base[a]) > (logits_abl[b] - logits_base[b]);
        });
        d.top_promoted.reserve((size_t) k);
        for (int32_t i = 0; i < k; ++i) {
            d.top_promoted.push_back(make_shift(idxs[(size_t) i]));
        }

        std::partial_sort(idxs.begin(), idxs.begin() + k, idxs.end(), [&](int32_t a, int32_t b) {
            return (logits_abl[a] - logits_base[a]) < (logits_abl[b] - logits_base[b]);
        });
        d.top_suppressed.reserve((size_t) k);
        for (int32_t i = 0; i < k; ++i) {
            d.top_suppressed.push_back(make_shift(idxs[(size_t) i]));
        }
    }

    return d;
}

llama_lab_vector_drift llama_lab_compute_vector_drift(
        const float * vec_a,
        const float * vec_b,
        int32_t       dim) {
    llama_lab_vector_drift r;
    if (!vec_a || !vec_b || dim <= 0) {
        return r;
    }
    double dot   = 0.0;
    double norm_a = 0.0;
    double norm_b = 0.0;
    double diff_sq = 0.0;
    for (int32_t i = 0; i < dim; ++i) {
        const double a = (double) vec_a[i];
        const double b = (double) vec_b[i];
        const double d = b - a;
        dot     += a * b;
        norm_a  += a * a;
        norm_b  += b * b;
        diff_sq += d * d;
    }
    const double na = std::sqrt(norm_a);
    const double nb = std::sqrt(norm_b);
    const double l2 = std::sqrt(diff_sq);
    r.l2_distance = (float) l2;
    r.relative_l2 = (na > 1e-12) ? (float) (l2 / na) : (float) l2;
    r.cosine_sim  = (na > 1e-12 && nb > 1e-12) ? (float) std::clamp(dot / (na * nb), -1.0, 1.0) : 1.0f;
    return r;
}

int32_t llama_lab_orthonormalize_rows(
        std::vector<float> & basis_row_major,
        int32_t              rank,
        int32_t              dim) {
    if (rank <= 0 || dim <= 0 || basis_row_major.size() < (size_t) rank * (size_t) dim) {
        return 0;
    }
    std::vector<std::vector<double>> orth;
    orth.reserve((size_t) rank);

    for (int32_t r = 0; r < rank; ++r) {
        std::vector<double> v((size_t) dim);
        const float * src = basis_row_major.data() + (size_t) r * (size_t) dim;
        for (int32_t i = 0; i < dim; ++i) {
            v[(size_t) i] = (double) src[i];
        }
        // Two passes of modified Gram-Schmidt for numerical stability
        for (int pass = 0; pass < 2; ++pass) {
            for (const auto & q : orth) {
                double dot = 0.0;
                for (int32_t i = 0; i < dim; ++i) {
                    dot += v[(size_t) i] * q[(size_t) i];
                }
                for (int32_t i = 0; i < dim; ++i) {
                    v[(size_t) i] -= dot * q[(size_t) i];
                }
            }
        }
        double norm_sq = 0.0;
        for (int32_t i = 0; i < dim; ++i) {
            norm_sq += v[(size_t) i] * v[(size_t) i];
        }
        const double norm = std::sqrt(norm_sq);
        if (norm > 1e-8) {
            for (int32_t i = 0; i < dim; ++i) {
                v[(size_t) i] /= norm;
            }
            orth.push_back(std::move(v));
        }
    }

    const int32_t eff_rank = (int32_t) orth.size();
    basis_row_major.resize((size_t) eff_rank * (size_t) dim);
    for (int32_t r = 0; r < eff_rank; ++r) {
        float * dst = basis_row_major.data() + (size_t) r * (size_t) dim;
        for (int32_t i = 0; i < dim; ++i) {
            dst[i] = (float) orth[(size_t) r][(size_t) i];
        }
    }
    return eff_rank;
}
