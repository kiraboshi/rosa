#pragma once

#include "src/llama-ext.h"
#include "ggml-backend.h"

#include <atomic>
#include <charconv>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace mobiinfer {

// The context owns the capture. No tensor, model or context pointer crosses
// over to the UI thread. Only the inference thread touches the working buffer.
class NeuronCapture final : public llama_graph_observer {
public:
    explicit NeuronCapture(int64_t id) : session(id) {}
    const int64_t session;

    void arm(bool enabled) {
        std::lock_guard<std::mutex> lock(mutex);
        result.reset();
        ++serial;
        pending.store(enabled ? serial : 0);
    }

    std::optional<std::vector<float>> take() {
        std::lock_guard<std::mutex> lock(mutex);
        auto values = std::move(result);
        result.reset();
        return values;
    }

    bool begin() noexcept override {
        if (!pending.load()) {
            return false;
        }
        recording = pending.exchange(0);
        return recording != 0;
    }

    bool wants(const ggml_tensor & t) const noexcept override {
        return !failed && !full && identify(t).has_value();
    }

    void read(const ggml_tensor & t) noexcept override {
        const auto source = identify(t);
        if (!source) {
            return;
        }
        try {
            // Dense/shared [neurons, tokens], routed [neurons, slots, tokens].
            // Slots are local to this token, not persistent expert IDs.
            const size_t width = t.ne[0];
            const int token_dim = source->routed ? 2 : 1;
            const size_t last = (t.ne[token_dim] - 1) * t.nb[token_dim];
            const int64_t slots = source->routed ? t.ne[1] : 1;
            if (values.empty()) {
                values.push_back(0); // set to 1 if the snapshot hits the cap
            }
            for (int64_t slot = 0; slot < slots; ++slot) {
                if (width + 3 > max_floats - values.size()) {
                    full = true;
                    values.front() = 1;
                    break;
                }
                values.push_back(static_cast<float>(source->layer));
                values.push_back(static_cast<float>(source->routed ? slot : -1));
                values.push_back(static_cast<float>(width));
                const size_t start = values.size();
                values.resize(start + width);
                const size_t offset = last + slot * t.nb[1];
                if (t.type == GGML_TYPE_F32) {
                    ggml_backend_tensor_get(&t, values.data() + start, offset, width * sizeof(float));
                } else {
                    std::vector<ggml_fp16_t> half(width);
                    ggml_backend_tensor_get(&t, half.data(), offset, width * sizeof(ggml_fp16_t));
                    ggml_fp16_to_fp32_row(half.data(), values.data() + start, width);
                }
            }
        } catch (...) {
            failed = true;
        }
    }

    void end(bool success) noexcept override {
        std::lock_guard<std::mutex> lock(mutex);
        if (recording == serial) {
            result.emplace();
            if (success && !failed) {
                result->swap(values);
            }
        }
        std::vector<float>().swap(values);
        recording = 0;
        failed = full = false;
    }

    // The isolated lab and live capture must agree on supported tensor layouts.
    struct Source {
        int layer;
        bool routed;
    };

    static std::optional<Source> identify(const ggml_tensor & t) noexcept {
        std::string_view name(t.name);
        if (name.substr(0, 4) != "ffn_") {
            return {};
        }
        name.remove_prefix(4);
        const bool routed = name.substr(0, 4) == "moe_";
        if (routed) {
            name.remove_prefix(4);
        }
        const auto dash = name.find('-');
        const auto op = name.substr(0, dash);
        // Exclude masked split-phase intermediates and pre-gate tensors.
        if (dash == name.npos || (op != "swiglu" && op != "geglu" && op != "reglu" &&
                op != "swiglu_limited" && op != "swiglu_oai")) {
            return {};
        }
        name.remove_prefix(dash + 1);
        int layer = -1;
        const auto parsed = std::from_chars(name.data(), name.data() + name.size(), layer);
        if (parsed.ec != std::errc{} || parsed.ptr != name.data() + name.size() || layer < 0 ||
                (t.type != GGML_TYPE_F32 && t.type != GGML_TYPE_F16) || t.nb[0] != ggml_type_size(t.type) ||
                t.ne[0] <= 0 || t.ne[1] <= 0 || t.ne[2] <= 0 || t.ne[3] != 1 || (!routed && t.ne[2] != 1)) {
            return {};
        }
        return Source{layer, routed};
    }

private:
    static constexpr size_t max_floats = 1024 * 1024;
    std::mutex mutex;
    uint64_t serial = 0;
    std::atomic<uint64_t> pending{0};
    std::optional<std::vector<float>> result;
    uint64_t recording = 0;
    bool failed = false;
    bool full = false;
    std::vector<float> values;
};

// Bind only the main context, never a speculative draft or vision encoder.
void attach_neuron_capture(llama_context * ctx);
void with_neuron_lab(std::function<void(llama_context *)> run);
std::string run_neuron_lab_json(const std::string & op, const std::string & payload_json);

} // namespace mobiinfer
