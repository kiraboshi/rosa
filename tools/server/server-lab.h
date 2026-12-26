#pragma once

#include "common.h"
#include "llama.h"
#include "server-chat.h"
#include "server-common.h"

#include "src/llama-neuron-lab.h"
#include "src/llama-residual-proj.h"

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

using json = nlohmann::ordered_json;

enum server_lab_op : int32_t {
    SERVER_LAB_OP_INFO = 0,
    SERVER_LAB_OP_GET_STATE,
    SERVER_LAB_OP_SET_INTERVENTIONS,
    SERVER_LAB_OP_SET_DIRECTIONS,
    SERVER_LAB_OP_PROBE,
    SERVER_LAB_OP_COMPARE,
    SERVER_LAB_OP_SWEEP,
    SERVER_LAB_OP_RESET,
};

bool server_lab_op_from_name(const std::string & name, server_lab_op & out);

struct server_lab_runtime_state {
    uint64_t                                     epoch = 0;
    std::string                                  directions_source; // "none", "file:<path>", or "live"
    std::vector<llama_residual_proj_spec_entry>  live_directions_specs;
    float                                        live_directions_scale = 0.0f;
};

struct server_lab_exec_context {
    llama_model *                      model          = nullptr;
    llama_context *                    ctx            = nullptr;
    const llama_vocab *                vocab          = nullptr;
    const server_chat_params *         chat_params    = nullptr;
    std::string                        model_name;
    int32_t                            n_batch        = 512;
    int32_t                            n_ctx_slot     = 4096;
    int32_t                            n_slots_total  = 1;
    int32_t                            n_slots_busy   = 0;
    std::string *                      loaded_rp_path = nullptr;
    server_lab_runtime_state *         state          = nullptr;
    std::atomic<bool> *                abort_flag     = nullptr;
    bool                               allow_scratch_context = true;
    std::function<void()>              clear_all_slots;
};

struct server_lab_exec_result {
    bool        ok          = false;
    int         http_status = 200;
    std::string error_msg;
    json        body;
};

// JSON conversion helpers (also unit-tested standalone)
llama_lab_intervention_spec server_lab_parse_interventions(const json & j);
json                        server_lab_interventions_to_json(const llama_lab_intervention_spec & spec);

std::vector<llama_residual_proj_spec_entry> server_lab_parse_direction_entries(
        const json & j_entries,
        int32_t      n_embd);

llama_neuron_probe_config server_lab_parse_probe_config(const json & j);

// Repetition / degeneracy loop detector for safe autonomous ablation runs.
// Returns true if the generated token tail exhibits pathological repetition.
bool server_lab_detect_degeneracy_loop(
        const std::vector<llama_token> & tokens,
        int32_t                          max_single_repeat = 8,
        int32_t                          max_ngram_repeats = 5);

// Execute any Neuron Laboratory operation on the inference worker thread.
server_lab_exec_result server_lab_execute(
        server_lab_op             op,
        const json &              payload,
        server_lab_exec_context & ectx);
