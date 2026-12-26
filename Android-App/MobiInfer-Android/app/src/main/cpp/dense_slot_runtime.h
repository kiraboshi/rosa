#pragma once

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

struct llama_model_kv_override;

namespace mobiinfer {

// Explicit backend mode for auxiliary (Tier 1 resident / specialist) dense model slots.
enum class AuxBackendMode : int32_t {
    CPU_KLEIDIAI = 0, // Pinned to ARM CPU (KleidiAI/NEON); zero HTP/VTCM contention
    VULKAN_GPU   = 1, // Vulkan GPU offload with automatic CPU fallback
    HTP_ARBITED  = 2, // Shared Hexagon HTP0 serialized behind htp_arbiter_mutex()
};

struct AuxSlotConfig {
    std::string    model_path;
    AuxBackendMode backend_mode = AuxBackendMode::CPU_KLEIDIAI;
    int32_t        n_ctx        = 4096;
    int32_t        n_threads    = 4;
    bool           low_vmem     = false;
    // Optional JSON object mapping GGUF KV keys to int/double/bool/string overrides
    // (e.g. {"dory2.num_loops": 1, "dory2.recurrent_kv_cache_mode": "last_loop"}).
    std::string    kv_overrides_json;
};

struct AuxCompletionRequest {
    std::string system_prompt;
    std::string user_prompt;
    int32_t     max_tokens      = 400;
    float       temperature     = 0.0f;
    bool        enable_thinking = false;
    std::string json_schema;
};

struct AuxCompletionResult {
    bool        ok            = false;
    std::string text;
    std::string finish_reason; // "stop" | "length" | "error"
    std::string error;
    int32_t     prompt_tokens = 0;
    int32_t     gen_tokens    = 0;
    int64_t     elapsed_ms    = 0;
};

// Parses a JSON object into a null-terminated llama_model_kv_override vector.
// Returns false and populates err_out on malformed JSON or unsupported value types.
bool parse_kv_overrides_json(
        const std::string & json_str,
        std::vector<llama_model_kv_override> & out,
        std::string & err_out);

// Process-wide mutex serializing model-load initialization so MoeRuntime's
// ScopedEnvGuard mutations never overlap a sibling dense/auxiliary model load.
std::mutex & model_load_init_mutex();

// Process-wide mutex arbitrating HTP0 graph execution whenever an auxiliary slot
// uses AuxBackendMode::HTP_ARBITED on the shared ggml_hexagon_session.
std::mutex & htp_arbiter_mutex();

// Handle-keyed manager for auxiliary compact dense/hybrid models (e.g. Tier 1
// always-resident Decision classifier or NVIDIA Dory 2.0 4B specialist).
//
// Concurrency guarantees:
// - Slot lookup grabs a std::shared_ptr under slots_mtx_ and releases slots_mtx_
//   before acquiring the slot's own exec_mtx, so two slots never block each other
//   and close(handle) cannot UAF an in-flight completion.
// - CPU_KLEIDIAI slots never touch HTP0 or LLAMA_MOE_* env vars and execute
//   truly concurrently alongside a primary Hexagon MoE runtime.
class DenseSlotManager {
public:
    DenseSlotManager();
    ~DenseSlotManager();

    DenseSlotManager(const DenseSlotManager &) = delete;
    DenseSlotManager & operator=(const DenseSlotManager &) = delete;

    // Opens a new auxiliary slot and returns a positive handle (> 0), or 0 on failure.
    int64_t open_slot(const AuxSlotConfig & cfg, std::string & err_out);

    // Executes one isolated single-turn completion on the slot identified by `handle`.
    AuxCompletionResult run_completion(int64_t handle, const AuxCompletionRequest & req);

    // Removes `handle` from the table; underlying llama_context/llama_model tear down
    // once any in-flight completion finishes.
    bool close_slot(int64_t handle);

    // Closes all auxiliary slots (called during engine shutdown).
    void close_all();

    // Returns JSON stats for `handle` (or {"open":false} when unknown).
    std::string slot_stats_json(int64_t handle) const;

    // Sum of estimated resident RAM (decimal MB) across all open auxiliary slots.
    int32_t total_estimated_ram_mb() const;

    // Number of currently open auxiliary slots.
    size_t open_count() const;

private:
    struct Slot;
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

DenseSlotManager & dense_slot_manager();

} // namespace mobiinfer
