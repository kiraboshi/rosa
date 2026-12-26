#include "server-lab.h"

#include <cstdio>
#include <vector>

#define CHECK(cond) do { \
    if (!(cond)) { \
        std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        return 1; \
    } \
} while (0)

int main() {
    // 1. Round-trip interventions JSON parsing & serialization
    const json req = {
        {"neurons", json::array({
            {{"layer", 3}, {"site", "residual_post_ffn"}, {"op", "clamp"}, {"indices", {1, 5}}, {"value", 0.0f}, {"values", {0.25f, -0.5f}}},
            {{"layer", 4}, {"site", "ffn_hidden"},        {"op", "zero"},  {"indices", {10}}},
        })},
        {"heads", json::array({
            {{"layer", 2}, {"heads", {0, 3}}, {"op", "scale"}, {"scale", 0.5f}},
        })},
        {"experts", json::array({
            {{"layer", 5}, {"experts", {7, 12}}, {"op", "disable"}},
            {{"layer", 5}, {"experts", {1}},     {"op", "force"}},
        })},
    };

    const auto parsed = server_lab_parse_interventions(req);
    CHECK(parsed.neurons.size() == 2);
    CHECK(parsed.neurons[0].layer == 3);
    CHECK(parsed.neurons[0].site == LLAMA_LAB_SITE_RESIDUAL_POST_FFN);
    CHECK(parsed.neurons[0].op == LLAMA_LAB_OP_CLAMP);
    CHECK(parsed.neurons[0].values.size() == 2);
    CHECK(parsed.heads.size() == 1);
    CHECK(parsed.heads[0].scale == 0.5f);
    CHECK(parsed.experts.size() == 2);
    CHECK(parsed.experts[0].op == LLAMA_LAB_MOE_DISABLE);
    CHECK(parsed.experts[1].op == LLAMA_LAB_MOE_FORCE);

    const json roundtrip = server_lab_interventions_to_json(parsed);
    CHECK(roundtrip["neurons"].size() == 2);
    CHECK(roundtrip["heads"].size() == 1);
    CHECK(roundtrip["experts"].size() == 2);

    // 2. Direction entries parsing (both single vector and rank-k basis)
    const json dir_entries = json::array({
        {{"layer", 1}, {"sublayer", "attn"}, {"strength", 0.8f}, {"vectors", {1.0f, 0.0f, 0.0f, 0.0f}}},
        {{"layer", 2}, {"sublayer", "both"}, {"strength", 1.0f}, {"vectors", {{1.0f, 0.0f, 0.0f, 0.0f}, {0.0f, 1.0f, 0.0f, 0.0f}}}},
    });
    const auto dirs = server_lab_parse_direction_entries(dir_entries, 4);
    CHECK(dirs.size() == 2);
    CHECK(dirs[0].rank == 1 && dirs[0].sublayer == 0);
    CHECK(dirs[1].rank == 2 && dirs[1].sublayer == 2);

    // 3. Degeneracy loop watchdog
    CHECK(!server_lab_detect_degeneracy_loop({ 1, 2, 3, 4, 5, 6, 7, 8, 9, 10 }));
    CHECK( server_lab_detect_degeneracy_loop({ 1, 2, 99, 99, 99, 99, 99, 99, 99, 99 }));
    CHECK( server_lab_detect_degeneracy_loop({ 5, 10, 20, 30, 10, 20, 30, 10, 20, 30, 10, 20, 30, 10, 20, 30 }));
    CHECK(!server_lab_detect_degeneracy_loop({ 10, 20, 30, 10, 20, 30, 10, 20, 31 }));

    std::printf("test-server-lab: ALL PASSED\n");
    return 0;
}
