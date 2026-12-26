#include "ggml.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"

#include "src/llama-neuron-lab.h"
#include "src/llama-residual-proj.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

#define CHECK(cond) do { \
    if (!(cond)) { \
        std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        return 1; \
    } \
} while (0)

#define CHECK_NEAR(a, b, eps) do { \
    const double _va = (double)(a); \
    const double _vb = (double)(b); \
    if (std::fabs(_va - _vb) > (eps)) { \
        std::fprintf(stderr, "FAIL %s:%d: %s (%.6f) != %s (%.6f) within %.6f\n", \
                     __FILE__, __LINE__, #a, _va, #b, _vb, (double)(eps)); \
        return 1; \
    } \
} while (0)

static ggml_backend_buffer_type_t cpu_buft_selector(int32_t) {
    return ggml_backend_cpu_buffer_type();
}

static int test_neuron_affine_and_head_mask() {
    llama_lab_intervention_spec spec;
    // Layer 0 RESIDUAL_POST_FFN: zero idx 0, scale idx 1 by 2.0, clamp idx 2 to 5.5, add +3.0 to idx 3
    spec.neurons.push_back({ 0, LLAMA_LAB_SITE_RESIDUAL_POST_FFN, LLAMA_LAB_OP_ZERO,  { 0 }, 0.0f, {} });
    spec.neurons.push_back({ 0, LLAMA_LAB_SITE_RESIDUAL_POST_FFN, LLAMA_LAB_OP_SCALE, { 1 }, 2.0f, {} });
    spec.neurons.push_back({ 0, LLAMA_LAB_SITE_RESIDUAL_POST_FFN, LLAMA_LAB_OP_CLAMP, { 2 }, 5.5f, {} });
    spec.neurons.push_back({ 0, LLAMA_LAB_SITE_RESIDUAL_POST_FFN, LLAMA_LAB_OP_ADD,   { 3 }, 3.0f, {} });
    // Layer 0 ATTN_HEADS: 2 heads x head_dim 2 => zero head 0, keep head 1
    spec.heads.push_back({ 0, { 0 }, 0.0f });

    llama_neuron_lab lab;
    CHECK(lab.compile(spec, /*n_layer=*/2, /*n_embd=*/4, { 8, 8 }, { 2, 2 }, /*n_embd_head=*/2, /*n_expert=*/0, cpu_buft_selector));
    CHECK(lab.is_active());
    CHECK(lab.n_layers_active() == 1);

    ggml_backend_t cpu = ggml_backend_cpu_init();
    CHECK(cpu != nullptr);

    std::vector<uint8_t> meta(ggml_tensor_overhead() * 64 + ggml_graph_overhead_custom(64, false));
    ggml_init_params gp = { meta.size(), meta.data(), true };
    ggml_context * ctx = ggml_init(gp);
    ggml_cgraph * gf = ggml_new_graph_custom(ctx, 64, false);

    ggml_tensor * inp_res  = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, 4, 2);
    ggml_tensor * inp_head = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, 4, 1);
    ggml_set_input(inp_res);
    ggml_set_input(inp_head);

    ggml_tensor * out_res  = lab.apply_site(ctx, inp_res, 0, LLAMA_LAB_SITE_RESIDUAL_POST_FFN);
    ggml_tensor * out_head = lab.apply_attn_heads(ctx, inp_head, 0);
    ggml_set_output(out_res);
    ggml_set_output(out_head);
    ggml_build_forward_expand(gf, out_res);
    ggml_build_forward_expand(gf, out_head);

    ggml_backend_sched_t sched = ggml_backend_sched_new(&cpu, nullptr, 1, 64, false, true);
    CHECK(ggml_backend_sched_alloc_graph(sched, gf));

    const float x_res[8]  = { 10.0f, 3.0f, -7.0f, 1.5f,  2.0f, -4.0f, 99.0f, 0.25f };
    const float x_head[4] = { 1.0f, 2.0f, 3.0f, 4.0f };
    ggml_backend_tensor_set(inp_res,  x_res,  0, sizeof(x_res));
    ggml_backend_tensor_set(inp_head, x_head, 0, sizeof(x_head));

    CHECK(ggml_backend_sched_graph_compute(sched, gf) == GGML_STATUS_SUCCESS);

    float y_res[8]  = {};
    float y_head[4] = {};
    ggml_backend_tensor_get(out_res,  y_res,  0, sizeof(y_res));
    ggml_backend_tensor_get(out_head, y_head, 0, sizeof(y_head));

    // Token 0: [10*0, 3*2, 5.5, 1.5+3] = [0, 6, 5.5, 4.5]
    CHECK_NEAR(y_res[0], 0.0f, 1e-5);
    CHECK_NEAR(y_res[1], 6.0f, 1e-5);
    CHECK_NEAR(y_res[2], 5.5f, 1e-5);
    CHECK_NEAR(y_res[3], 4.5f, 1e-5);
    // Token 1: [0, -8, 5.5, 3.25]
    CHECK_NEAR(y_res[4],  0.0f, 1e-5);
    CHECK_NEAR(y_res[5], -8.0f, 1e-5);
    CHECK_NEAR(y_res[6],  5.5f, 1e-5);
    CHECK_NEAR(y_res[7],  3.25f, 1e-5);

    // Head 0 zeroed, Head 1 intact
    CHECK_NEAR(y_head[0], 0.0f, 1e-5);
    CHECK_NEAR(y_head[1], 0.0f, 1e-5);
    CHECK_NEAR(y_head[2], 3.0f, 1e-5);
    CHECK_NEAR(y_head[3], 4.0f, 1e-5);

    ggml_backend_sched_free(sched);
    ggml_free(ctx);
    ggml_backend_free(cpu);
    return 0;
}

static int test_moe_router_and_weight_scale() {
    llama_lab_intervention_spec spec;
    // Disable expert 0, force expert 3, scale weight of expert 3 by 0.5
    spec.experts.push_back({ 0, LLAMA_LAB_MOE_DISABLE,      { 0 }, 0.0f });
    spec.experts.push_back({ 0, LLAMA_LAB_MOE_FORCE,        { 3 }, 0.0f });
    spec.experts.push_back({ 0, LLAMA_LAB_MOE_SCALE_WEIGHT, { 3 }, 0.5f });

    llama_neuron_lab lab;
    CHECK(lab.compile(spec, 1, 4, { 8 }, { 2 }, 2, /*n_expert=*/4, cpu_buft_selector));

    ggml_backend_t cpu = ggml_backend_cpu_init();
    std::vector<uint8_t> meta(ggml_tensor_overhead() * 64 + ggml_graph_overhead_custom(64, false));
    ggml_init_params gp = { meta.size(), meta.data(), true };
    ggml_context * ctx = ggml_init(gp);
    ggml_cgraph * gf = ggml_new_graph_custom(ctx, 64, false);

    ggml_tensor * probs   = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, 4, 1);
    ggml_tensor * sel_ids = ggml_new_tensor_2d(ctx, GGML_TYPE_I32, 2, 1);
    ggml_tensor * weights = ggml_new_tensor_3d(ctx, GGML_TYPE_F32, 1, 2, 1);
    ggml_set_input(probs);
    ggml_set_input(sel_ids);
    ggml_set_input(weights);

    ggml_tensor * biased  = lab.apply_moe_router_bias(ctx, probs, 0);
    ggml_tensor * scaledw = lab.apply_moe_expert_scale(ctx, weights, sel_ids, 0);
    ggml_set_output(biased);
    ggml_set_output(scaledw);
    ggml_build_forward_expand(gf, biased);
    ggml_build_forward_expand(gf, scaledw);

    ggml_backend_sched_t sched = ggml_backend_sched_new(&cpu, nullptr, 1, 64, false, true);
    CHECK(ggml_backend_sched_alloc_graph(sched, gf));

    const float   p_in[4] = { 0.9f, 0.05f, 0.04f, 0.01f };
    const int32_t ids[2]  = { 3, 1 };
    const float   w_in[2] = { 0.8f, 0.2f };
    ggml_backend_tensor_set(probs,   p_in, 0, sizeof(p_in));
    ggml_backend_tensor_set(sel_ids, ids,  0, sizeof(ids));
    ggml_backend_tensor_set(weights, w_in, 0, sizeof(w_in));

    CHECK(ggml_backend_sched_graph_compute(sched, gf) == GGML_STATUS_SUCCESS);

    float p_out[4] = {};
    float w_out[2] = {};
    ggml_backend_tensor_get(biased,  p_out, 0, sizeof(p_out));
    ggml_backend_tensor_get(scaledw, w_out, 0, sizeof(w_out));

    CHECK(p_out[0] < -1e8f);
    CHECK(p_out[3] >  1e5f);
    CHECK_NEAR(w_out[0], 0.4f, 1e-5); // expert 3 scaled by 0.5
    CHECK_NEAR(w_out[1], 0.2f, 1e-5); // expert 1 unchanged

    ggml_backend_sched_free(sched);
    ggml_free(ctx);
    ggml_backend_free(cpu);
    return 0;
}

static int test_live_directional_projection() {
    // Basis: [1, 1, 0, 0] and [2, 2, 0, 0] (rank-1 after orthonormalization => [1/sqrt(2), 1/sqrt(2), 0, 0])
    llama_residual_proj_spec_entry e;
    e.layer          = 0;
    e.sublayer       = 2; // both attn and ffn (deduped to 1 unique pair)
    e.strength       = 1.0f;
    e.rank           = 2;
    e.orthonormalize = true;
    e.basis_row_major = { 1.0f, 1.0f, 0.0f, 0.0f,  2.0f, 2.0f, 0.0f, 0.0f };

    llama_residual_proj proj;
    CHECK(proj.load_from_specs({ e }, /*n_layer=*/2, /*n_embd=*/4, /*scale=*/1.0f, cpu_buft_selector));
    CHECK(proj.is_active());
    CHECK(proj.n_layers_active() == 1);
    CHECK(proj.max_rank() == 1);
    CHECK(proj.n_unique_pairs() == 1);

    ggml_backend_t cpu = ggml_backend_cpu_init();
    std::vector<uint8_t> meta(ggml_tensor_overhead() * 64 + ggml_graph_overhead_custom(64, false));
    ggml_init_params gp = { meta.size(), meta.data(), true };
    ggml_context * ctx = ggml_init(gp);
    ggml_cgraph * gf = ggml_new_graph_custom(ctx, 64, false);

    ggml_tensor * inp = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, 4, 1);
    ggml_set_input(inp);
    ggml_tensor * out = proj.apply_attn(ctx, inp, 0, 1.0f);
    ggml_set_output(out);
    ggml_build_forward_expand(gf, out);

    ggml_backend_sched_t sched = ggml_backend_sched_new(&cpu, nullptr, 1, 64, false, true);
    CHECK(ggml_backend_sched_alloc_graph(sched, gf));

    // x = [3, 1, 5, -2]; projection onto u=[1,1,0,0]/sqrt(2) is [2, 2, 0, 0]
    // x' = x - [2, 2, 0, 0] = [1, -1, 5, -2], so u^T x' == 0!
    const float x[4] = { 3.0f, 1.0f, 5.0f, -2.0f };
    ggml_backend_tensor_set(inp, x, 0, sizeof(x));
    CHECK(ggml_backend_sched_graph_compute(sched, gf) == GGML_STATUS_SUCCESS);

    float y[4] = {};
    ggml_backend_tensor_get(out, y, 0, sizeof(y));
    CHECK_NEAR(y[0],  1.0f, 1e-4);
    CHECK_NEAR(y[1], -1.0f, 1e-4);
    CHECK_NEAR(y[2],  5.0f, 1e-4);
    CHECK_NEAR(y[3], -2.0f, 1e-4);
    CHECK_NEAR(y[0] + y[1], 0.0f, 1e-4);

    ggml_backend_sched_free(sched);
    ggml_free(ctx);
    ggml_backend_free(cpu);
    return 0;
}

static int test_math_analytics() {
    const float act[4] = { 0.0f, -4.0f, 3.0f, 1.0f };
    const auto st = llama_lab_compute_activation_stats(2, LLAMA_LAB_SITE_RESIDUAL_POST_FFN, act, 4, 2, true, 0);
    CHECK(st.layer == 2);
    CHECK_NEAR(st.l2_norm, std::sqrt(26.0), 1e-4);
    CHECK_NEAR(st.max_abs, 4.0f, 1e-5);
    CHECK_NEAR(st.sparsity_near_zero, 0.25f, 1e-5);
    CHECK(st.top_abs.size() == 2 && st.top_abs[0].first == 1);
    CHECK(st.top_pos.size() == 2 && st.top_pos[0].first == 2);
    CHECK(st.top_neg.size() == 2 && st.top_neg[0].first == 1);
    CHECK(st.raw.size() == 4);

    // Distribution diff: identical logits -> KL=0, JS=0, L1=0, top1_flipped=false
    const float l_a[4] = { 2.0f, 1.0f, 0.0f, -1.0f };
    const float l_b[4] = { 0.0f, 3.5f, 0.0f, -1.0f };
    const auto same = llama_lab_compute_distribution_diff(l_a, l_a, 4, 2);
    CHECK_NEAR(same.kl_base_to_abl, 0.0f, 1e-6);
    CHECK(!same.top1_flipped);

    const auto diff = llama_lab_compute_distribution_diff(l_a, l_b, 4, 2);
    CHECK(diff.kl_base_to_abl > 0.5f);
    CHECK(diff.js_divergence > 0.0f);
    CHECK(diff.top1_flipped);
    CHECK(diff.top1_base_id == 0 && diff.top1_abl_id == 1);
    CHECK(diff.top_promoted[0].id == 1);
    CHECK(diff.top_suppressed[0].id == 0);

    // Vector drift
    const float v1[2] = { 1.0f, 0.0f };
    const float v2[2] = { 0.0f, 1.0f };
    const auto dr = llama_lab_compute_vector_drift(v1, v2, 2);
    CHECK_NEAR(dr.cosine_sim, 0.0f, 1e-5);
    CHECK_NEAR(dr.l2_distance, std::sqrt(2.0), 1e-5);

    return 0;
}

int main() {
    if (test_neuron_affine_and_head_mask() != 0) return 1;
    if (test_moe_router_and_weight_scale() != 0) return 1;
    if (test_live_directional_projection() != 0) return 1;
    if (test_math_analytics() != 0) return 1;
    std::printf("test-neuron-lab: ALL PASSED\n");
    return 0;
}
