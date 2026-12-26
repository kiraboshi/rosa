// Host integration test. Link against the repository's llama and ggml builds.
// The two tiny models are generated entirely in memory.
#include "../neuron_lab.h"
#include "gguf.h"

#include <cassert>
#include <cmath>
#include <cstdio>
#include <string>

static void weights(ggml_tensor * t, void *) {
    assert(t->type == GGML_TYPE_F32 || t->type == GGML_TYPE_F16);
    std::vector<float> data(ggml_nelements(t));
    for (size_t i = 0; i < data.size(); ++i) {
        // Keep RoPE frequencies and quantization scales nonzero.
        data[i] = t->ne[1] == 1 ? 1.0f : 0.05f * std::sin(0.3f * i);
    }
    if (t->type == GGML_TYPE_F32) {
        ggml_backend_tensor_set(t, data.data(), 0, ggml_nbytes(t));
    } else {
        std::vector<ggml_fp16_t> half(data.size());
        ggml_fp32_to_fp16_row(data.data(), half.data(), data.size());
        ggml_backend_tensor_set(t, half.data(), 0, ggml_nbytes(t));
    }
}

static llama_model * make_model(bool moe) {
    gguf_context * meta = gguf_init_empty();
    const std::string arch = moe ? "qwen3moe" : "llama";
    gguf_set_val_str(meta, "general.architecture", arch.c_str());
    auto number = [&](const char * key, uint32_t value) {
        gguf_set_val_u32(meta, (arch + "." + key).c_str(), value);
    };
    number("context_length", 512);
    number("embedding_length", 64);
    number("block_count", 2);
    number("feed_forward_length", 128);
    number("attention.head_count", 4);
    number("attention.head_count_kv", 2);
    gguf_set_val_f32(meta, (arch + ".attention.layer_norm_rms_epsilon").c_str(), 1e-5f);
    if (moe) {
        number("expert_count", 4);
        number("expert_used_count", 2);
        number("expert_feed_forward_length", 128);
    }
    const char * tokens[] = {"<unk>", "<s>", "</s>", "a", "b", "c", "d", "\xe2\x96\x81"};
    number("vocab_size", 8);
    gguf_set_val_str(meta, "tokenizer.ggml.model", "llama");
    gguf_set_arr_str(meta, "tokenizer.ggml.tokens", tokens, 8);
    auto params = llama_model_default_params();
    params.n_gpu_layers = 0;
    auto * model = llama_model_init_from_user(meta, weights, nullptr, params);
    gguf_free(meta);
    assert(model);
    return model;
}

static void check_routed_readback() {
    auto * ctx = ggml_init({4096, nullptr, true});
    auto * t = ggml_new_tensor_3d(ctx, GGML_TYPE_F16, 2, 2, 3);
    auto * buf = ggml_backend_alloc_ctx_tensors_from_buft(ctx, ggml_backend_cpu_buffer_type());
    assert(buf);
    ggml_fp16_t data[12];
    for (int i = 0; i < 12; ++i) {
        data[i] = ggml_fp32_to_fp16(i - 10.0f);
    }
    ggml_backend_tensor_set(t, data, 0, sizeof(data));
    mobiinfer::NeuronCapture probe(1);
    probe.arm(true);
    assert(probe.begin());
    ggml_set_name(t, "ffn_moe_swiglu_a-7");
    assert(!probe.wants(*t));
    ggml_set_name(t, "ffn_moe_swiglu-7");
    assert(probe.wants(*t));
    probe.read(*t);
    probe.end(true);
    const std::vector<float> expected = {0, 7, 0, 2, -2, -1, 7, 1, 2, 0, 1};
    assert(probe.take() == expected);
    ggml_backend_buffer_free(buf);
    ggml_free(ctx);
}

static void check_model(bool moe) {
    auto * model = make_model(moe);
    auto params = llama_context_default_params();
    params.n_ctx = 512;
    params.n_threads = params.n_threads_batch = 1;
    auto * ctx = llama_init_from_model(model, params);
    assert(ctx);
    auto probe = std::make_shared<mobiinfer::NeuronCapture>(1);
    llama_set_graph_observer(ctx, probe);
    auto decode = [&](int n) {
        llama_token tokens[] = {1, 4, 5};
        const int status = llama_decode(ctx, llama_batch_get_one(tokens, n));
        assert(status == 0);
        auto * logits = llama_get_logits_ith(ctx, -1);
        return std::vector<float>(logits, logits + 8);
    };
    const auto baseline = decode(3);
    assert(!probe->take());
    llama_memory_clear(llama_get_memory(ctx), true);
    probe->arm(true);
    const auto captured = decode(3);
    assert(baseline == captured);
    auto data = probe->take();
    assert(data && data->size() == 1 + (moe ? 4 : 2) * (128 + 3));
    assert(data->front() == 0);
    for (size_t i = 1; i < data->size(); i += 131) {
        const int row = (i - 1) / 131;
        assert((*data)[i] == (moe ? row / 2 : row));
        assert((*data)[i + 1] == (moe ? row % 2 : -1));
        assert((*data)[i + 2] == 128);
        bool nonzero = false;
        for (size_t k = i + 3; k < i + 131; ++k) {
            assert(std::isfinite((*data)[k]));
            nonzero |= (*data)[k] != 0;
        }
        assert(nonzero);
    }
    decode(1);
    assert(!probe->take());
    probe->arm(true);
    decode(1); // graph reuse
    assert(probe->take());
    probe->arm(true);
    assert(probe->begin());
    probe->arm(false);
    probe->end(true);
    assert(!probe->take());

    using namespace mobiinfer::lab;
    // A scratch pass must leave both the chat state and a pending live
    // observation intact, including when an edit is rejected.
    probe->arm(true);
    const auto live_position = llama_memory_seq_pos_max(llama_get_memory(ctx), 0);
    const auto parsed = tokenize(model, "abc");
    assert(!parsed.empty());
    bool too_long = false;
    try { tokenize(model, std::string(100, 'a')); } catch (const std::runtime_error &) { too_long = true; }
    assert(too_long);
    auto tokens = std::vector<llama_token>{1, 4, 5};
    auto sample = inspect(ctx, tokens);
    assert(sample == *data);
    const auto strongest = std::max_element(sample.begin() + 4, sample.begin() + 132,
        [](float a, float b) { return std::abs(a) < std::abs(b); });
    const int index = strongest - sample.begin() - 4;
    const int slot = moe ? 0 : -1;
    const auto base = Pass({{0, slot, index, 0}}, false).run(ctx, tokens);
    assert(base.hits.front().before == *strongest);
    assert(base.hits.front().after == *strongest);
    for (float gain : {0.f, 0.5f, 2.f, -1.f}) {
        const auto changed = Pass({{0, slot, index, gain}}, true).run(ctx, tokens);
        assert(changed.hits.front().before == *strongest);
        assert(changed.hits.front().after == *strongest * gain);
        assert(changed.layers.at(0) != base.layers.at(0));
        assert(changed.probabilities != base.probabilities);
    }
    const auto multi = Pass({{0, slot, index, 0}, {1, slot, 0, -1}}, true).run(ctx, tokens);
    assert(multi.hits.size() == 2 && multi.hits[0].after == 0 && multi.hits[1].after == -multi.hits[1].before);
    for (auto bad : std::vector<Edit>{{4, slot, 0, 0}, {0, slot, 128, 0}, {0, slot, 1, 100}}) {
        bool rejected = false;
        try { Pass({bad}, true).run(ctx, tokens); } catch (const std::runtime_error &) { rejected = true; }
        assert(rejected);
    }
    assert(inspect(ctx, tokens) == sample);
    assert(llama_memory_seq_pos_max(llama_get_memory(ctx), 0) == live_position);
    assert(!probe->take());
    const auto next = decode(1);
    assert(probe->take());
    llama_memory_clear(llama_get_memory(ctx), true);
    decode(3);
    decode(1);
    decode(1);
    assert(decode(1) == next);
    llama_memory_clear(llama_get_memory(ctx), true);
    assert(decode(3) == baseline);
    llama_free(ctx);
    llama_model_free(model);
}

int main() {
    llama_backend_init();
    check_routed_readback();
    check_model(false);
    check_model(true);
    llama_backend_free();
    std::puts("Neuron capture passed");
}
