package com.mobiinfer.demo

import com.mobiinfer.demo.agent.device.FakePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    @Test
    fun curatedGeneralCatalogNarrowsStockListAndPreservesHighQualityPicks() {
        val curatedNpu16 = ModelCatalog.curatedModelsFor(
            backend = RuntimeBackend.NPU_HEXAGON,
            role = ModelRole.GENERAL,
            deviceRamGb = 16,
        )
        val ids = curatedNpu16.map { it.id }

        // High-quality curated picks are present.
        assertTrue(ids.contains("qwen4-35b-a3b-q2k"))
        assertTrue(ids.contains("qwen4-35b-a3b"))
        assertTrue(ids.contains("qwen4-35b-a3b-gsq-rco-q3k"))
        assertTrue(ids.contains("minicpm5-15b-a2.5b-q3k-compact"))
        assertTrue(ids.contains("minicpm5-15b-a2.5b-q40"))
        assertTrue(ids.contains("dory2-4b-q4km"))
        assertTrue(ids.contains("qwen3-vl-4b-instruct"))

        // Redundant legacy stock models are excluded unless already installed.
        assertFalse(ids.contains("qwen35-35b-a3b"))
        assertFalse(ids.contains("qwen3-30b-a3b"))
        assertFalse(ids.contains("sage-a1.5"))
        assertFalse(ids.contains("minicpm-v-4_7"))
        assertFalse(ids.contains("q2k-full"))

        // Decision-only and image models do not leak into the General list.
        assertFalse(ids.contains("qwen3-1.7b-decision-q4km"))
        assertFalse(ids.contains("qwen3-0.6b-decision-q8"))
        assertFalse(curatedNpu16.any { it.isImage })
    }

    @Test
    fun curatedCatalogFiltersByDeviceRamAndSurfacesAlreadyInstalledLegacyModels() {
        val curated12 = ModelCatalog.curatedModelsFor(
            backend = RuntimeBackend.NPU_HEXAGON,
            role = ModelRole.GENERAL,
            deviceRamGb = 12,
            includeInstalledLegacy = { it.id == "sage-a1.5" },
        )
        val ids12 = curated12.map { it.id }

        // 16 GB-only Max IQ tier is hidden on 12 GB devices unless installed.
        assertFalse(ids12.contains("qwen4-35b-a3b-gsq-rco-q3k"))
        // Installed legacy model remains visible so the user can still run or delete it.
        assertTrue(ids12.contains("sage-a1.5"))
    }

    @Test
    fun defaultDecisionDownloadMatchesThePublishedQ4Bundle() {
        val model = requireNotNull(ModelCatalog.defaultModelForRole(ModelRole.DECISION, RuntimeBackend.CPU, deviceRamGb = 12))
        assertEquals("Qwen3-1.7B-Q4_K_M.gguf", model.ggufRemotePath)
        assertEquals("unsloth/Qwen3-1.7B-GGUF", model.hfRepo)
        assertEquals(model.hfRepo, model.msRepo)
        assertEquals(1_107_409_472L, model.ggufBytes)
        assertEquals(model.ggufBytes, model.totalBytes)
        assertEquals("dc4836c71a28a136d2a5b782b8465b6f", model.ggufMd5)
    }

    @Test
    fun decisionRoleCatalogExposesCompactAndDory2ModelsWithCorrectDefaults() {
        val decision16 = ModelCatalog.curatedModelsFor(
            backend = RuntimeBackend.NPU_HEXAGON,
            role = ModelRole.DECISION,
            deviceRamGb = 16,
        )
        val ids = decision16.map { it.id }
        assertTrue(ids.contains("qwen3-1.7b-decision-q4km"))
        assertTrue(ids.contains("qwen3-0.6b-decision-q8"))
        assertTrue(ids.contains("dory2-4b-q4km"))

        assertEquals(
            "qwen3-1.7b-decision-q4km",
            ModelCatalog.defaultModelForRole(ModelRole.DECISION, RuntimeBackend.NPU_HEXAGON, deviceRamGb = 16)?.id,
        )
        assertEquals(
            "qwen3-0.6b-decision-q8",
            ModelCatalog.defaultModelForRole(ModelRole.DECISION, RuntimeBackend.NPU_HEXAGON, deviceRamGb = 8)?.id,
        )
    }

    @Test
    fun dory2MetadataDeclaresLoopedRecurrenceAndDualRoles() {
        val dory = requireNotNull(ModelInfo.findModelFor("dory2-4b-q4km", RuntimeBackend.NPU_HEXAGON))
        assertTrue(dory.isLoopedRecurrent)
        assertEquals(2, dory.defaultLoopCount)
        assertEquals(4, dory.maxLoopCount)
        assertEquals("last_loop", dory.defaultRecurrentKvMode)
        assertTrue(dory.isHybridGdn)
        assertTrue(dory.supportsUltraLongContext)
        assertTrue(dory.isDecisionCapable)
        assertTrue(ModelRole.GENERAL in dory.roles)
        assertTrue(ModelRole.DECISION in dory.roles)
        assertEquals(3100, dory.estimatedRamMb)
        assertEquals(BackendPreference.GPU_VULKAN, dory.preferredBackend)
        val vulkan = DeviceTierProfile(RuntimeBackend.GPU_VULKAN)
        val cpu = DeviceTierProfile(RuntimeBackend.CPU)
        for (role in dory.roles) {
            assertEquals(RuntimeBackend.CPU, ModelCatalog.resolveExecutionBackend(dory, role, cpu))
            assertEquals(RuntimeBackend.GPU_VULKAN, ModelCatalog.resolveExecutionBackend(dory, role, vulkan))
        }
    }

    @Test
    fun optionDExecutionBackendAndResidencyTierRespectHardwareConstraints() {
        val decision17b = requireNotNull(ModelInfo.findModelFor("qwen3-1.7b-decision-q4km", RuntimeBackend.NPU_HEXAGON))
        val dory = requireNotNull(ModelInfo.findModelFor("dory2-4b-q4km", RuntimeBackend.NPU_HEXAGON))
        val qwen4 = requireNotNull(ModelInfo.findModelFor("qwen4-35b-a3b-q2k", RuntimeBackend.NPU_HEXAGON))
        val moss = requireNotNull(ModelInfo.findModelFor("sd-moss-image-q4", RuntimeBackend.NPU_HEXAGON))

        val flagship16 = DeviceTierProfile(RuntimeBackend.NPU_HEXAGON, totalRamGb = 16, lowVmem = false)
        val mid12 = DeviceTierProfile(RuntimeBackend.NPU_HEXAGON, totalRamGb = 12, lowVmem = false)
        val lowVmem12 = DeviceTierProfile(RuntimeBackend.NPU_HEXAGON, totalRamGb = 12, lowVmem = true)

        // Tier 1 decision model pins to CPU KleidiAI so it executes concurrently with HTP MoE.
        assertEquals(RuntimeBackend.CPU, ModelCatalog.resolveExecutionBackend(decision17b, ModelRole.DECISION, flagship16))
        assertEquals(ResidencyTier.FAST_RESIDENT, ModelCatalog.resolveResidencyTier(decision17b, ModelRole.DECISION, mid12))

        // Dory 2.0 4B is FAST_RESIDENT as Decision on 16 GB, but swaps on 12 GB to protect primary MoE window.
        assertEquals(ResidencyTier.FAST_RESIDENT, ModelCatalog.resolveResidencyTier(dory, ModelRole.DECISION, flagship16))
        assertEquals(ResidencyTier.QUEUED_SWAP, ModelCatalog.resolveResidencyTier(dory, ModelRole.DECISION, mid12))
        assertEquals(RuntimeBackend.CPU, ModelCatalog.resolveExecutionBackend(dory, ModelRole.DECISION, lowVmem12))

        // Tier 2 General MoE owns HTP; Tier 3 Image swaps on HTP.
        assertEquals(RuntimeBackend.NPU_HEXAGON, ModelCatalog.resolveExecutionBackend(qwen4, ModelRole.GENERAL, flagship16))
        assertEquals(ResidencyTier.PRIMARY_HEAVY, ModelCatalog.resolveResidencyTier(qwen4, ModelRole.GENERAL, flagship16))
        assertEquals(ResidencyTier.QUEUED_SWAP, ModelCatalog.resolveResidencyTier(moss, ModelRole.IMAGE, flagship16))
    }

    @Test
    fun coResidentBudgetDeductionClampsSafelyToPlannerFloor() {
        val decision17b = requireNotNull(ModelInfo.findModelFor("qwen3-1.7b-decision-q4km", RuntimeBackend.NPU_HEXAGON))
        assertEquals(1550, ModelCatalog.computeCoResidentReservedMb(listOf(decision17b)))
        // 10200 - 1550 = 8650 -> aligned to 100 MB step (8700).
        assertEquals(8700, ModelCatalog.adjustedPrimaryBudgetMb(10200, listOf(decision17b)))
        // Never drops below planner floor (3800 MB).
        assertEquals(3800, ModelCatalog.adjustedPrimaryBudgetMb(4500, listOf(decision17b)))
    }

    @Test
    fun prefsStorePersistsRoleBindingsAndDory2Loops() {
        val prefs = FakePreferences()
        assertTrue(ModelPrefsStore.isCuratedCatalogOnly(prefs))
        assertTrue(ModelPrefsStore.isDecisionResidentEnabled(prefs))
        assertEquals(2, ModelPrefsStore.getDory2NumLoops(prefs))

        // Default decision model is resolved when no explicit binding is saved.
        val defDecision = ModelPrefsStore.getSelectedModelForRole(prefs, ModelRole.DECISION, RuntimeBackend.NPU_HEXAGON, deviceRamGb = 16)
        assertEquals("qwen3-1.7b-decision-q4km", defDecision?.id)

        // Explicit decision binding persists independently of General selection.
        ModelPrefsStore.setSelectedModelForRole(prefs, ModelRole.DECISION, "dory2-4b-q4km")
        ModelPrefsStore.setSelectedModelForRole(prefs, ModelRole.GENERAL, "minicpm5-15b-a2.5b-q40")
        assertEquals(
            "dory2-4b-q4km",
            ModelPrefsStore.getSelectedModelForRole(prefs, ModelRole.DECISION, RuntimeBackend.NPU_HEXAGON, deviceRamGb = 16)?.id,
        )
        assertEquals(
            "minicpm5-15b-a2.5b-q40",
            ModelPrefsStore.getSelectedModelForRole(prefs, ModelRole.GENERAL, RuntimeBackend.NPU_HEXAGON, deviceRamGb = 16)?.id,
        )

        // Dory 2.0 loop count clamps to [1, 4] and flags runtime reload when changed.
        ModelPrefsStore.setDory2NumLoops(prefs, 9)
        assertEquals(4, ModelPrefsStore.getDory2NumLoops(prefs))
        assertTrue(ModelPrefsStore.consumeRuntimeReloadPending(prefs))

        // Unsupported image role on CPU returns null cleanly.
        assertNull(ModelPrefsStore.getSelectedModelForRole(prefs, ModelRole.IMAGE, RuntimeBackend.CPU))
        assertNotNull(ModelPrefsStore.getSelectedModelForRole(prefs, ModelRole.IMAGE, RuntimeBackend.NPU_HEXAGON))
    }
}
