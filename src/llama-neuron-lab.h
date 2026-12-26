#pragma once

#include "ggml.h"
#include "ggml-backend.h"

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <utility>
#include <vector>

// Hook sites inside each transformer block where live neuron/channel
// interventions and activation probes can attach using pure GGML ops
// (compatible with CPU, GPU, and Qualcomm Hexagon HTP backends).
enum llama_lab_site : int32_t {
    LLAMA_LAB_SITE_RESIDUAL_POST_ATTN = 0, // [n_embd, T] after attn + residual add
    LLAMA_LAB_SITE_RESIDUAL_POST_FFN  = 1, // [n_embd, T] after FFN + residual add (layer output)
    LLAMA_LAB_SITE_ATTN_OUT           = 2, // [n_embd, T] attention output before residual add
    LLAMA_LAB_SITE_FFN_OUT            = 3, // [n_embd, T] FFN output before residual add
    LLAMA_LAB_SITE_FFN_HIDDEN         = 4, // [n_ff,   T] dense / shared-expert FFN hidden activations before down_proj
    LLAMA_LAB_SITE_COUNT              = 5,
};

const char * llama_lab_site_name(llama_lab_site site);
bool         llama_lab_site_from_name(const std::string & name, llama_lab_site & out);

// Affine elementwise intervention operations:
//   y' = y * scale + bias
// Pure GGML ops (ggml_mul + ggml_add), zero CPU fallback on Hexagon HTP.
enum llama_lab_op : int32_t {
    LLAMA_LAB_OP_ZERO  = 0, // scale = 0,     bias = 0
    LLAMA_LAB_OP_SCALE = 1, // scale = value, bias = 0
    LLAMA_LAB_OP_CLAMP = 2, // scale = 0,     bias = value  (mean / constant clamping)
    LLAMA_LAB_OP_ADD   = 3, // scale = 1,     bias = value  (additive steering)
};

const char * llama_lab_op_name(llama_lab_op op);
bool         llama_lab_op_from_name(const std::string & name, llama_lab_op & out);

struct llama_lab_neuron_rule {
    int32_t              layer = 0;
    llama_lab_site       site  = LLAMA_LAB_SITE_RESIDUAL_POST_FFN;
    llama_lab_op         op    = LLAMA_LAB_OP_ZERO;
    std::vector<int32_t> indices; // empty => all dimensions at this site
    float                value = 0.0f;
    std::vector<float>   values;  // optional per-index override matching indices.size()
};

struct llama_lab_head_rule {
    int32_t              layer = 0;
    std::vector<int32_t> heads; // empty => all attention heads in this layer
    float                scale = 0.0f; // 0.0 => zero-ablate head; >0 / <0 => scale head output
};

enum llama_lab_moe_op : int32_t {
    LLAMA_LAB_MOE_DISABLE      = 0, // add -1e9 to selection_probs[e] before top-k
    LLAMA_LAB_MOE_FORCE        = 1, // add +1e6 to selection_probs[e] before top-k
    LLAMA_LAB_MOE_BIAS         = 2, // add value to selection_probs[e] before top-k
    LLAMA_LAB_MOE_SCALE_WEIGHT = 3, // multiply post-routing weight of expert e by value
};

const char * llama_lab_moe_op_name(llama_lab_moe_op op);
bool         llama_lab_moe_op_from_name(const std::string & name, llama_lab_moe_op & out);

struct llama_lab_moe_rule {
    int32_t              layer = 0;
    llama_lab_moe_op     op    = LLAMA_LAB_MOE_DISABLE;
    std::vector<int32_t> experts; // empty => all experts in this layer
    float                value = 0.0f;
};

struct llama_lab_intervention_spec {
    std::vector<llama_lab_neuron_rule> neurons;
    std::vector<llama_lab_head_rule>   heads;
    std::vector<llama_lab_moe_rule>    experts;

    bool empty() const {
        return neurons.empty() && heads.empty() && experts.empty();
    }
};

struct llama_lab_site_tensors {
    struct ggml_tensor * scale = nullptr; // [dim] F32 (nullptr if all 1.0)
    struct ggml_tensor * bias  = nullptr; // [dim] F32 (nullptr if all 0.0)
    int32_t              dim   = 0;
};

struct llama_lab_layer_tensors {
    llama_lab_site_tensors sites[LLAMA_LAB_SITE_COUNT];
    struct ggml_tensor *   head_mask         = nullptr; // [n_head * n_embd_head] F32
    struct ggml_tensor *   moe_router_bias   = nullptr; // [n_expert] F32
    struct ggml_tensor *   moe_expert_scale  = nullptr; // [1, n_expert] F32 (for ggml_get_rows)
};

// Model-level compiled live ablation & intervention engine.
// Allocates device tensors on each target layer's backend buffer type.
// When inactive or a layer/site has no rule, every apply_* method is an O(1) no-op
// adding zero nodes to the GGML compute graph.
class llama_neuron_lab {
public:
    llama_neuron_lab();
    ~llama_neuron_lab();

    llama_neuron_lab(const llama_neuron_lab &) = delete;
    llama_neuron_lab & operator=(const llama_neuron_lab &) = delete;

    // Compile intervention rules into backend device tensors.
    // Throws std::runtime_error on invalid layer/index bounds or allocation failure.
    bool compile(
            const llama_lab_intervention_spec & spec,
            int32_t                             n_layer,
            int32_t                             n_embd,
            const std::vector<int32_t> &        n_ff_per_layer,
            const std::vector<int32_t> &        n_head_per_layer,
            int32_t                             n_embd_head,
            int32_t                             n_expert,
            const std::function<ggml_backend_buffer_type_t(int32_t)> & select_buft);

    bool    is_active() const          { return active_; }
    int32_t n_layers_active() const    { return n_layers_active_; }
    size_t  total_bytes() const        { return total_bytes_; }
    const llama_lab_intervention_spec & spec() const { return spec_; }

    const llama_lab_layer_tensors * layer(int32_t il) const;

    // Apply per-channel affine intervention (y' = y * scale + bias) at (il, site).
    // Safe no-op if inactive, out of bounds, no rule at (il, site), or cur->ne[0] != expected dim.
    struct ggml_tensor * apply_site(
            struct ggml_context * ctx0,
            struct ggml_tensor *  cur,
            int32_t               il,
            llama_lab_site        site) const;

    // Apply attention head mask to kqv_out [n_embd_head * n_head, T] before wo projection.
    struct ggml_tensor * apply_attn_heads(
            struct ggml_context * ctx0,
            struct ggml_tensor *  cur,
            int32_t               il) const;

    // Add router bias/mask [n_expert] to selection_probs [n_expert, T] before top-k.
    struct ggml_tensor * apply_moe_router_bias(
            struct ggml_context * ctx0,
            struct ggml_tensor *  selection_probs,
            int32_t               il) const;

    // Scale routed expert weights [1, n_expert_used, T] by per-expert factor gathered via selected_experts.
    struct ggml_tensor * apply_moe_expert_scale(
            struct ggml_context * ctx0,
            struct ggml_tensor *  weights,
            struct ggml_tensor *  selected_experts,
            int32_t               il) const;

private:
    void clear();

    bool                                 active_          = false;
    int32_t                              n_layers_active_ = 0;
    size_t                               total_bytes_     = 0;
    llama_lab_intervention_spec          spec_;
    std::vector<llama_lab_layer_tensors> layers_;
    std::vector<struct ggml_context *>   ctxs_;
    std::vector<ggml_backend_buffer_t>   bufs_;
};

//
// Probe configuration & mechanistic interpretability analytics
//

struct llama_neuron_probe_config {
    bool                 enabled             = false;
    std::vector<int32_t> layers;             // empty when enabled => all layers [0..n_layer-1]
    bool                 capture_residual    = true;
    bool                 capture_attn_out    = false;
    bool                 capture_ffn_out     = false;
    bool                 capture_ffn_hidden  = false;
    bool                 capture_moe_router  = false;
    int32_t              top_k_neurons       = 16;
    bool                 return_raw_residual = false;
    int32_t              raw_dim_limit       = 0; // 0 => full dim
    int32_t              logit_lens_top_k    = 0; // >0 => compute Logit Lens per captured residual layer
    uint64_t             generation          = 0;

    bool wants_layer(int32_t il, int32_t n_layer) const;
};

struct llama_lab_token_prob {
    int32_t id    = 0;
    float   logit = 0.0f;
    float   prob  = 0.0f;
};

struct llama_neuron_activation_stats {
    int32_t                                 layer              = 0;
    llama_lab_site                          site               = LLAMA_LAB_SITE_RESIDUAL_POST_FFN;
    int32_t                                 dim                = 0;
    float                                   l2_norm            = 0.0f;
    float                                   rms                = 0.0f;
    float                                   mean               = 0.0f;
    float                                   std_dev            = 0.0f;
    float                                   max_abs            = 0.0f;
    float                                   sparsity_near_zero = 0.0f; // fraction with |x| < 1e-4
    std::vector<std::pair<int32_t, float>>  top_abs;
    std::vector<std::pair<int32_t, float>>  top_pos;
    std::vector<std::pair<int32_t, float>>  top_neg;
    std::vector<float>                      raw; // optional raw vector
};

struct llama_logit_lens_layer {
    int32_t                           layer       = 0;
    float                             entropy     = 0.0f;
    float                             kl_to_final = 0.0f;
    std::vector<llama_lab_token_prob> top_tokens;
};

struct llama_moe_router_layer {
    int32_t                                layer          = 0;
    int32_t                                n_expert       = 0;
    float                                  router_entropy = 0.0f;
    std::vector<int32_t>                   selected_experts;
    std::vector<float>                     selected_weights;
    std::vector<std::pair<int32_t, float>> top_probs;
};

struct llama_neuron_probe_result {
    std::vector<llama_neuron_activation_stats> activations;
    std::vector<llama_logit_lens_layer>        logit_lens;
    std::vector<llama_moe_router_layer>        moe_routing;
    // Retained last-token raw residual vectors per layer (used internally for Logit Lens and A/B drift)
    std::vector<std::pair<int32_t, std::vector<float>>> residual_vectors;

    void clear() {
        activations.clear();
        logit_lens.clear();
        moe_routing.clear();
        residual_vectors.clear();
    }
};

struct llama_lab_logit_shift {
    int32_t id          = 0;
    float   logit_base  = 0.0f;
    float   logit_abl   = 0.0f;
    float   delta_logit = 0.0f;
    float   prob_base   = 0.0f;
    float   prob_abl    = 0.0f;
    float   delta_prob  = 0.0f;
};

struct llama_lab_distribution_diff {
    float                              kl_base_to_abl  = 0.0f; // D_KL(P_base || P_abl)
    float                              kl_abl_to_base  = 0.0f; // D_KL(P_abl || P_base)
    float                              js_divergence   = 0.0f; // Jensen-Shannon divergence (nats)
    float                              l1_prob_shift   = 0.0f; // 0.5 * sum |P_base - P_abl| (TV distance)
    float                              entropy_base    = 0.0f;
    float                              entropy_abl     = 0.0f;
    int32_t                            top1_base_id    = -1;
    int32_t                            top1_abl_id     = -1;
    bool                               top1_flipped    = false;
    std::vector<llama_lab_logit_shift> top_promoted;   // largest positive delta_logit
    std::vector<llama_lab_logit_shift> top_suppressed; // largest negative delta_logit
};

struct llama_lab_vector_drift {
    float l2_distance  = 0.0f;
    float relative_l2  = 0.0f;
    float cosine_sim   = 1.0f;
};

// Pure-math analysis helpers (usable from server, llama_context, and host unit tests)
llama_neuron_activation_stats llama_lab_compute_activation_stats(
        int32_t        layer,
        llama_lab_site site,
        const float *  data,
        int32_t        dim,
        int32_t        top_k,
        bool           copy_raw,
        int32_t        raw_limit);

std::vector<llama_lab_token_prob> llama_lab_top_k_probs(
        const float * logits,
        int32_t       n_vocab,
        int32_t       top_k,
        float *       out_entropy = nullptr);

float llama_lab_kl_divergence_from_logits(
        const float * logits_p,
        const float * logits_q,
        int32_t       n_vocab);

llama_lab_distribution_diff llama_lab_compute_distribution_diff(
        const float * logits_base,
        const float * logits_abl,
        int32_t       n_vocab,
        int32_t       top_k);

llama_lab_vector_drift llama_lab_compute_vector_drift(
        const float * vec_a,
        const float * vec_b,
        int32_t       dim);

// Modified Gram-Schmidt orthonormalization on row-major [rank, dim] vectors in float64.
// Returns the effective rank (number of linearly independent non-zero basis vectors kept).
int32_t llama_lab_orthonormalize_rows(
        std::vector<float> & basis_row_major,
        int32_t              rank,
        int32_t              dim);

//
// Clean C++ engine bridge for server-lab (avoids exposing private llama_model / llama_context internals)
//

struct llama_model;
struct llama_context;
struct llama_residual_proj_spec_entry;
struct llama_residual_proj_layer_info;

struct llama_lab_model_arch_info {
    std::string          arch_name;
    int32_t              n_layer       = 0;
    int32_t              n_embd        = 0;
    int32_t              n_ff          = 0;
    int32_t              n_head        = 0;
    int32_t              n_head_kv     = 0;
    int32_t              n_embd_head   = 0;
    int32_t              n_vocab       = 0;
    int32_t              n_expert      = 0;
    int32_t              n_expert_used = 0;
    int32_t              n_ff_exp      = 0;
    int32_t              n_ff_shexp    = 0;
    std::vector<int32_t> recurrent_layers;
};

bool    llama_lab_get_model_arch_info(const struct llama_model * model, llama_lab_model_arch_info & out);
int32_t llama_lab_set_interventions(struct llama_model * model, const llama_lab_intervention_spec & spec);
int32_t llama_lab_clear_interventions(struct llama_model * model);
bool    llama_lab_get_interventions(
        const struct llama_model *    model,
        llama_lab_intervention_spec & out_spec,
        int32_t *                     out_active_layers = nullptr,
        size_t *                      out_bytes         = nullptr);

int32_t llama_lab_set_directions(
        struct llama_model *                                model,
        const std::vector<llama_residual_proj_spec_entry> & entries,
        float                                               scale);
bool    llama_lab_get_directions_info(
        const struct llama_model *                    model,
        float *                                       out_scale,
        int32_t *                                     out_active_layers,
        int32_t *                                     out_max_rank,
        size_t *                                      out_bytes,
        std::vector<llama_residual_proj_layer_info> * out_layers = nullptr);

void                              llama_lab_set_probe(struct llama_context * ctx, const llama_neuron_probe_config & cfg);
void                              llama_lab_clear_probe(struct llama_context * ctx);
const llama_neuron_probe_result * llama_lab_get_probe_result(const struct llama_context * ctx);
bool                              llama_lab_run_logit_lens(
        struct llama_context *                ctx,
        const float *                         final_logits,
        int32_t                               top_k,
        std::vector<llama_logit_lens_layer> & out_layers);

