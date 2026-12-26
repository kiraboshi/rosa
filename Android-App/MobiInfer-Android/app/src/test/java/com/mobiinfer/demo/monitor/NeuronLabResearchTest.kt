package com.mobiinfer.demo.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NeuronLabResearchTest {

    @Test
    fun sampledLayersIncludesEndpointsAndRespectsCap() {
        assertEquals(listOf(0, 1, 2, 3), NeuronLabResearch.sampledLayers(4, 12))
        val sampled = NeuronLabResearch.sampledLayers(40, 12)
        assertEquals(12, sampled.size)
        assertEquals(0, sampled.first())
        assertEquals(39, sampled.last())
        assertEquals(sampled.distinct(), sampled)
    }

    @Test
    fun parsesLogitLensAndMoeRouterFromProbeJson() {
        val json = """{
            "lab_epoch": 5,
            "final_entropy": 0.42,
            "logit_lens": [
                {"layer": 0, "entropy": 4.1, "kl_to_final": 3.5, "top_tokens": [{"id": 10, "token": " Paris", "logit": 9.2, "prob": 0.65}]}
            ],
            "moe_routing": [
                {"layer": 12, "n_expert": 64, "router_entropy": 1.8, "selected_experts": [3, 17], "selected_weights": [0.6, 0.4]}
            ]
        }"""
        val summary = NeuronLabResearch.parseProbeSummary(json)
        assertEquals(5L, summary.labEpoch)
        assertEquals(1, summary.logitLens.size)
        assertEquals(" Paris", summary.logitLens[0].topTokens[0].token)
        assertEquals(1, summary.moeRouting.size)
        assertEquals(listOf(3, 17), summary.moeRouting[0].selectedExperts)
    }

    @Test
    fun parsesRankedCausalSweepSummary() {
        val json = """{
            "target_token": {"id": 42, "token": " Paris"},
            "trials": [
                {"index": 0, "label": "L0", "kl_base_to_abl": 0.12, "target_logit_delta": -0.3, "top1_flipped": false, "top1_token": " Paris"},
                {"index": 1, "label": "L12", "kl_base_to_abl": 2.45, "target_logit_delta": -4.1, "top1_flipped": true, "top1_token": " Lyon"}
            ],
            "ranked_by_kl": [
                {"index": 1, "label": "L12", "kl_base_to_abl": 2.45},
                {"index": 0, "label": "L0", "kl_base_to_abl": 0.12}
            ]
        }"""
        val summary = NeuronLabResearch.parseSweepSummary(json)
        assertEquals(" Paris", summary.targetToken)
        assertEquals(2, summary.ranked.size)
        assertEquals("L12", summary.ranked[0].label)
        assertTrue(summary.ranked[0].top1Flipped)
        assertEquals(-4.1, summary.ranked[0].targetLogitDelta!!, 1e-6)
    }
}
