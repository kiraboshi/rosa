package com.mobiinfer.demo

/**
 * Functional role a model fills inside the multi-model runtime.
 *
 * - [GENERAL]: primary interactive chat / agent model (Tier 2 heavy HTP slot or compact standalone).
 * - [DECISION]: fast structured classifier / router / agent supervisor (Tier 1 resident fast lane).
 * - [IMAGE]: on-device text-to-image checkpoint (Tier 3 queued HTP swap lane).
 */
enum class ModelRole(val prefSuffix: String) {
    GENERAL("general"),
    DECISION("decision"),
    IMAGE("image");

    companion object {
        fun fromPrefSuffix(raw: String?): ModelRole? =
            entries.firstOrNull { it.prefSuffix.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * Option D hybrid-tiered residency class for a model instance.
 */
enum class ResidencyTier {
    /** Tier 1: compact dense model kept resident in RAM (CPU KleidiAI / Vulkan / arbited HTP). */
    FAST_RESIDENT,
    /** Tier 2: primary heavy Hexagon NPU MoE / general model owning elastic cache + KV snapshots. */
    PRIMARY_HEAVY,
    /** Tier 3: heavy specialist (image gen or secondary heavy model) loaded on demand via swap queue. */
    QUEUED_SWAP,
}

/**
 * Preferred accelerator policy for a model entry before hardware constraints are applied.
 */
enum class BackendPreference {
    /** Follow the device's probed active backend. */
    AUTO,
    /** Prefer Qualcomm Hexagon HTP (NPU). */
    NPU_HEXAGON,
    /** Prefer Vulkan GPU when available, else ARM CPU. */
    GPU_VULKAN,
    /** Pin to ARM CPU (KleidiAI/NEON) to avoid HTP session / VTCM contention with a primary MoE. */
    CPU_KLEIDIAI,
}

/**
 * Snapshot of hardware capabilities used to filter curated models and select execution backends.
 */
data class DeviceTierProfile(
    val backend: RuntimeBackend,
    val totalRamGb: Int = 16,
    val lowVmem: Boolean = false,
) {
    val isHighRam: Boolean get() = totalRamGb >= 15
    val isMidRam: Boolean get() = totalRamGb in 11..14
}

/**
 * Tailored, role-based catalog resolution and co-residency memory budgeting.
 *
 * Replaces exposing the raw stock list directly with a narrowed curated lineup
 * per [ModelRole] and hardware tier, while preserving access to already-installed
 * legacy or retired models so existing users can continue running or deleting them.
 */
object ModelCatalog {

    /**
     * Safety margin added per co-resident Tier 1 model for runtime scratch, KV, and allocator overhead.
     */
    const val CO_RESIDENT_OVERHEAD_MB = 256

    /**
     * Returns the curated, high-quality models eligible for [backend] (and optional [role]).
     *
     * Models outside the curated set (or retired entries) are excluded unless
     * [includeInstalledLegacy] reports local files already present on disk.
     */
    fun curatedModelsFor(
        backend: RuntimeBackend,
        role: ModelRole? = null,
        deviceRamGb: Int = 16,
        lowVmem: Boolean = false,
        includeInstalledLegacy: ((ModelInfo) -> Boolean)? = null,
    ): List<ModelInfo> = modelsForRole(
        backend = backend,
        role = role,
        curatedOnly = true,
        deviceRamGb = deviceRamGb,
        lowVmem = lowVmem,
        includeInstalledLegacy = includeInstalledLegacy,
    )

    /**
     * Lists models matching [backend] and optional [role]. When [curatedOnly] is true,
     * narrows to `model.curated && model.minDeviceRamGb <= deviceRamGb`, appending any
     * non-curated or retired models that already have files on disk.
     */
    fun modelsForRole(
        backend: RuntimeBackend,
        role: ModelRole? = null,
        curatedOnly: Boolean = true,
        deviceRamGb: Int = 16,
        lowVmem: Boolean = false,
        includeInstalledLegacy: ((ModelInfo) -> Boolean)? = null,
    ): List<ModelInfo> {
        fun matchesRole(m: ModelInfo): Boolean = role == null || role in m.roles
        fun fitsDevice(m: ModelInfo): Boolean {
            if (deviceRamGb > 0 && m.minDeviceRamGb > deviceRamGb) return false
            // On 32-bit low-VMEM Hexagon devices, keep only compact/compatible entries curated unless installed.
            if (lowVmem && m.residencyTier == ResidencyTier.QUEUED_SWAP && m.isImage) return false
            return true
        }

        val active = ModelInfo.AVAILABLE_MODELS
            .filter { it.isSupportedOn(backend) && matchesRole(it) }
            .map { it.resolvedForBackend(backend) }

        val selected = if (!curatedOnly) {
            active
        } else {
            val curated = active.filter { it.curated && fitsDevice(it) }
            val installedLegacy = if (includeInstalledLegacy != null) {
                active.filter { (!it.curated || !fitsDevice(it)) && includeInstalledLegacy(it) }
            } else {
                emptyList()
            }
            curated + installedLegacy
        }

        val installedRetired = if (includeInstalledLegacy != null) {
            ModelInfo.RETIRED_MODELS
                .filter { it.isSupportedOn(backend) && matchesRole(it) }
                .map { it.resolvedForBackend(backend) }
                .filter(includeInstalledLegacy)
        } else {
            emptyList()
        }

        return if (installedRetired.isEmpty()) selected else selected + installedRetired
    }

    /**
     * Picks the recommended curated default model for [role] on the given hardware tier.
     */
    fun defaultModelForRole(
        role: ModelRole,
        backend: RuntimeBackend,
        deviceRamGb: Int = 16,
        lowVmem: Boolean = false,
    ): ModelInfo? {
        val candidates = curatedModelsFor(
            backend = backend,
            role = role,
            deviceRamGb = deviceRamGb,
            lowVmem = lowVmem,
        )
        if (candidates.isEmpty()) return null
        return when (role) {
            ModelRole.GENERAL -> {
                if (backend.isHexagonNpu) {
                    val preferredId = if (deviceRamGb >= 12) "qwen4-35b-a3b-q2k" else "minicpm5-15b-a2.5b-q3k-compact"
                    candidates.firstOrNull { it.id == preferredId }
                        ?: candidates.firstOrNull { it.id == "dory2-4b-q4km" }
                        ?: candidates.first()
                } else {
                    candidates.firstOrNull { it.id == "dory2-4b-q4km" }
                        ?: candidates.firstOrNull { it.id == "qwen3-vl-4b-instruct" }
                        ?: candidates.first()
                }
            }

            ModelRole.DECISION -> {
                val preferredId = if (deviceRamGb >= 12) "qwen3-1.7b-decision-q4km" else "qwen3-0.6b-decision-q8"
                candidates.firstOrNull { it.id == preferredId }
                    ?: candidates.firstOrNull { it.id == "qwen3-0.6b-decision-q8" }
                    ?: candidates.first()
            }

            ModelRole.IMAGE -> {
                candidates.firstOrNull { it.id == ModelInfo.DEFAULT_IMAGE_MODEL_ID }
                    ?: candidates.first()
            }
        }
    }

    /**
     * Resolves the runtime accelerator for [model] acting in [role] under Option D's
     * hybrid-tiered rules:
     *
     * - Tier 1 [ModelRole.DECISION] models pinned to [BackendPreference.CPU_KLEIDIAI] stay on
     *   [RuntimeBackend.CPU] so they execute truly concurrently with an HTP MoE general model.
     * - Dual-role compact models (like Dory 2.0 4B) serving [ModelRole.DECISION] run on CPU
     *   when co-resident with an HTP general model on <16 GB or low-VMEM devices, and may use
     *   Vulkan GPU or arbited HTP when headroom permits.
     */
    fun resolveExecutionBackend(
        model: ModelInfo,
        role: ModelRole,
        device: DeviceTierProfile,
        primaryUsesHexagon: Boolean = device.backend.isHexagonNpu,
    ): RuntimeBackend {
        if (role == ModelRole.IMAGE) {
            return if (device.backend.isHexagonNpu) RuntimeBackend.NPU_HEXAGON else RuntimeBackend.CPU
        }
        return when (model.preferredBackend) {
            BackendPreference.CPU_KLEIDIAI -> RuntimeBackend.CPU
            BackendPreference.GPU_VULKAN -> {
                if (device.backend == RuntimeBackend.GPU_VULKAN) RuntimeBackend.GPU_VULKAN else RuntimeBackend.CPU
            }
            BackendPreference.NPU_HEXAGON -> {
                if (device.backend.isHexagonNpu && (!device.lowVmem || role == ModelRole.GENERAL)) {
                    RuntimeBackend.NPU_HEXAGON
                } else {
                    RuntimeBackend.CPU
                }
            }
            BackendPreference.AUTO -> {
                if (role == ModelRole.DECISION && primaryUsesHexagon) {
                    // Protect HTP session / VTCM and 32-bit low-VMEM from secondary contention by default.
                    if (device.lowVmem || !device.isHighRam) RuntimeBackend.CPU else RuntimeBackend.CPU
                } else {
                    device.backend
                }
            }
        }
    }

    /**
     * Resolves the effective [ResidencyTier] for [model] when bound to [role].
     */
    fun resolveResidencyTier(
        model: ModelInfo,
        role: ModelRole,
        device: DeviceTierProfile,
    ): ResidencyTier = when (role) {
        ModelRole.IMAGE -> ResidencyTier.QUEUED_SWAP
        ModelRole.DECISION -> {
            // Compact dense models (<= 3.5 GB estimated) can stay always-resident on 12 GB+ devices.
            val ramMb = estimatedFootprintMb(model)
            val fitsResident = (device.totalRamGb >= 12 && ramMb <= 2048) ||
                (device.isHighRam && ramMb <= 3600)
            if (fitsResident && model.expertsDirectory == null) ResidencyTier.FAST_RESIDENT
            else ResidencyTier.QUEUED_SWAP
        }
        ModelRole.GENERAL -> {
            if (model.residencyTier == ResidencyTier.QUEUED_SWAP) ResidencyTier.QUEUED_SWAP
            else ResidencyTier.PRIMARY_HEAVY
        }
    }

    /**
     * Estimated resident RAM footprint in decimal MB for [model].
     */
    fun estimatedFootprintMb(model: ModelInfo): Int {
        if (model.estimatedRamMb > 0) return model.estimatedRamMb
        val bytes = model.installedBytes
        if (bytes <= 0L) return 1024
        val diskMb = (bytes / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return if (model.expertsDirectory != null) {
            // MoE bundles stream experts from flash; fixed resident core is bounded by memory budget.
            minOf(diskMb, ModelPrefsStore.DEFAULT_MEMORY_BUDGET_MB)
        } else {
            diskMb + CO_RESIDENT_OVERHEAD_MB
        }
    }

    /**
     * Total RAM in decimal MB that must be reserved from the primary MoE memory planner
     * to safely keep [residentModels] (e.g., Tier 1 decision slot) loaded simultaneously.
     */
    fun computeCoResidentReservedMb(residentModels: Collection<ModelInfo>): Int =
        residentModels.sumOf { model ->
            if (model.estimatedRamMb > 0) model.estimatedRamMb
            else estimatedFootprintMb(model)
        }

    /**
     * Deducts co-resident Tier 1 model memory from [baseBudgetMb] while respecting the native
     * MoE planner floor ([minFloorMb], default 3800 MB with lossless low-RAM slimming).
     */
    fun adjustedPrimaryBudgetMb(
        baseBudgetMb: Int,
        residentModels: Collection<ModelInfo>,
        minFloorMb: Int = ModelPrefsStore.MIN_MEMORY_BUDGET_MB,
    ): Int {
        val reserved = computeCoResidentReservedMb(residentModels)
        if (reserved <= 0) return baseBudgetMb
        val raw = (baseBudgetMb - reserved).coerceAtLeast(minFloorMb)
        return ModelPrefsStore.alignMemoryBudgetMb(raw, baseBudgetMb.coerceAtLeast(minFloorMb))
    }
}
