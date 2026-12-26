package com.mobiinfer.demo.monitor

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-Kotlin request builders and response parsers for Rosa's unified Neuron Laboratory
 * JSON bridge (`NeuronProbe.nativeLabJson` -> `server_lab_execute`).
 */
internal object NeuronLabResearch {

    data class TokenPred(val id: Int, val token: String, val logit: Double, val prob: Double)

    data class LogitLensLayer(
        val layer: Int,
        val entropy: Double,
        val klToFinal: Double,
        val topTokens: List<TokenPred>,
    )

    data class MoeRouterLayer(
        val layer: Int,
        val nExpert: Int,
        val routerEntropy: Double,
        val selectedExperts: List<Int>,
        val selectedWeights: List<Double>,
    )

    data class ProbeSummary(
        val labEpoch: Long,
        val finalEntropy: Double,
        val logitLens: List<LogitLensLayer>,
        val moeRouting: List<MoeRouterLayer>,
    )

    data class SweepRow(
        val label: String,
        val kl: Double,
        val targetLogitDelta: Double?,
        val top1Flipped: Boolean,
        val top1Token: String,
    )

    data class SweepSummary(
        val targetToken: String,
        val ranked: List<SweepRow>,
    )

    fun sampledLayers(nLayer: Int, maxCount: Int = 12): List<Int> {
        if (nLayer <= 0 || maxCount <= 0) return emptyList()
        if (nLayer <= maxCount) return (0 until nLayer).toList()
        val out = LinkedHashSet<Int>(maxCount)
        for (i in 0 until maxCount) {
            val idx = ((i.toLong() * (nLayer - 1)) / (maxCount - 1)).toInt()
            out.add(idx)
        }
        return out.toList()
    }

    fun buildProbePayload(prompt: String, layers: List<Int> = emptyList()): String =
        JSONObject().apply {
            put("prompt", prompt)
            if (layers.isNotEmpty()) put("layers", JSONArray(layers))
            put("capture_residual", true)
            put("capture_moe_router", true)
            put("top_k_neurons", 8)
            put("logit_lens_top_k", 3)
            put("logits_top_k", 5)
            put("timeout_ms", 30_000)
        }.toString()

    fun buildLayerSweepPayload(prompt: String, layers: List<Int>, site: String = "attn_out"): String =
        JSONObject().apply {
            put("prompt", prompt)
            put("max_tokens", 0)
            put("timeout_ms", 60_000)
            val trials = JSONArray()
            for (il in layers) {
                trials.put(JSONObject().apply {
                    put("label", "L$il")
                    put("interventions", JSONObject().apply {
                        put("neurons", JSONArray().put(JSONObject().apply {
                            put("layer", il)
                            put("site", site)
                            put("op", "zero")
                        }))
                    })
                })
            }
            put("trials", trials)
        }.toString()

    fun parseModelLayerCount(infoJson: String): Int =
        JSONObject(infoJson).optJSONObject("model")?.optInt("n_layer", 0) ?: 0

    fun parseProbeSummary(jsonStr: String): ProbeSummary {
        val root = JSONObject(jsonStr)
        val llArr = root.optJSONArray("logit_lens") ?: JSONArray()
        val logitLens = List(llArr.length()) { i ->
            val obj = llArr.getJSONObject(i)
            val tArr = obj.optJSONArray("top_tokens") ?: JSONArray()
            val toks = List(tArr.length()) { j ->
                val t = tArr.getJSONObject(j)
                TokenPred(
                    id = t.optInt("id", -1),
                    token = t.optString("token", ""),
                    logit = t.optDouble("logit", 0.0),
                    prob = t.optDouble("prob", 0.0),
                )
            }
            LogitLensLayer(
                layer = obj.optInt("layer", 0),
                entropy = obj.optDouble("entropy", 0.0),
                klToFinal = obj.optDouble("kl_to_final", 0.0),
                topTokens = toks,
            )
        }

        val mrArr = root.optJSONArray("moe_routing") ?: JSONArray()
        val moeRouting = List(mrArr.length()) { i ->
            val obj = mrArr.getJSONObject(i)
            val expArr = obj.optJSONArray("selected_experts") ?: JSONArray()
            val wArr = obj.optJSONArray("selected_weights") ?: JSONArray()
            MoeRouterLayer(
                layer = obj.optInt("layer", 0),
                nExpert = obj.optInt("n_expert", 0),
                routerEntropy = obj.optDouble("router_entropy", 0.0),
                selectedExperts = List(expArr.length()) { j -> expArr.getInt(j) },
                selectedWeights = List(wArr.length()) { j -> wArr.getDouble(j) },
            )
        }

        return ProbeSummary(
            labEpoch = root.optLong("lab_epoch", 0L),
            finalEntropy = root.optDouble("final_entropy", 0.0),
            logitLens = logitLens,
            moeRouting = moeRouting,
        )
    }

    fun parseSweepSummary(jsonStr: String): SweepSummary {
        val root = JSONObject(jsonStr)
        val targetToken = root.optJSONObject("target_token")?.optString("token", "") ?: ""
        val trialsArr = root.optJSONArray("trials") ?: JSONArray()
        val byIndex = HashMap<Int, JSONObject>(trialsArr.length())
        for (i in 0 until trialsArr.length()) {
            val t = trialsArr.getJSONObject(i)
            byIndex[t.optInt("index", i)] = t
        }

        val rankedArr = root.optJSONArray("ranked_by_kl") ?: JSONArray()
        val rows = ArrayList<SweepRow>(rankedArr.length())
        for (i in 0 until rankedArr.length()) {
            val rankEntry = rankedArr.getJSONObject(i)
            val idx = rankEntry.optInt("index", -1)
            val trial = byIndex[idx] ?: continue
            rows += SweepRow(
                label = trial.optString("label", "trial_$idx"),
                kl = trial.optDouble("kl_base_to_abl", rankEntry.optDouble("kl_base_to_abl", 0.0)),
                targetLogitDelta = if (trial.has("target_logit_delta")) trial.optDouble("target_logit_delta") else null,
                top1Flipped = trial.optBoolean("top1_flipped", false),
                top1Token = trial.optString("top1_token", ""),
            )
        }
        return SweepSummary(targetToken = targetToken, ranked = rows)
    }
}
