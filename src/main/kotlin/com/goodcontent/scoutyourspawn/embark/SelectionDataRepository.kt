package com.goodcontent.scoutyourspawn.embark

import com.goodcontent.scoutyourspawn.kit.ClassKit
import com.goodcontent.scoutyourspawn.kit.ClassKitRepository
import com.goodcontent.scoutyourspawn.kit.KitItemStackFactory
import com.goodcontent.scoutyourspawn.ClassSelectorScope
import com.goodcontent.scoutyourspawn.network.SyncClassesPacket
import com.goodcontent.lineage.PrestigePerks
import net.minecraft.server.MinecraftServer
import net.minecraftforge.fml.ModList
import org.slf4j.LoggerFactory

data class SelectionData(
    val mode: SelectionMode,
    val kits: List<ClassKit>,
    val embarkSettings: EmbarkSettings,
    val starterSchematicannon: Boolean = false
)

internal data class ProgressionPolicy(
    val mode: SelectionMode,
    val unlockedClassIds: Set<String>,
    val embarkBudget: Int,
    val starterSchematicannon: Boolean
)

internal object WorldLifecyclePolicy {
    fun resolve(server: MinecraftServer): ProgressionPolicy {
        val policy = PrestigePerks.activeOnboardingPolicy(server)
        val mode = when (policy.mode()) {
            PrestigePerks.OnboardingMode.SPAWN_ONLY -> SelectionMode.NONE
            PrestigePerks.OnboardingMode.CLASS -> SelectionMode.CLASS
            PrestigePerks.OnboardingMode.EMBARK -> SelectionMode.EMBARK_POINTS
        }
        return ProgressionPolicy(
            mode,
            policy.unlockedClassIds(),
            policy.embarkBudget(),
            policy.starterSchematicannon()
        )
    }
}

object SelectionDataRepository {
    private val logger = LoggerFactory.getLogger(SelectionDataRepository::class.java)
    private val canonicalClassIds = setOf(
        "wayfinder", "field_cook", "rail_scout", "flood_runner", "market_runner", "trail_wrangler"
    )

    @Volatile
    private var cached: SelectionData? = null

    fun load(server: MinecraftServer): SelectionData {
        val configured = EmbarkConfigRepository.load()
        if (configured.mode == SelectionMode.PROGRESSION && !ModList.get().isLoaded("lineage")) {
            logger.warn("Scout Your Spawn progression mode configured without lineage; using spawn-only selection")
            return publish(server, spawnOnlyFallback(configured))
        }
        if (configured.mode != SelectionMode.PROGRESSION) {
            return publish(server, configuredSelection(configured, ClassKitRepository::load))
        }

        val allKits = ClassKitRepository.load()
        return publish(server, resolveProgression(configured, allKits, WorldLifecyclePolicy.resolve(server)))
    }

    private fun publish(server: MinecraftServer, candidate: SelectionData): SelectionData {
        val active = ClassSelectorScope.isActiveIn(server)
        val effective = if (active && candidate.mode == SelectionMode.EMBARK_POINTS) {
            candidate.copy(embarkSettings = effectiveEmbarkPool(candidate.embarkSettings) { item ->
                val available = KitItemStackFactory.create(item.item, 1) != null
                if (!available) logger.warn("Ignoring unavailable Embark item '{}' ({})", item.id, item.item)
                available
            })
        } else candidate
        // Check exactly the payload this generation can send before replacing the live snapshot.
        SyncClassesPacket.fromSelectionData(active, effective)
        cached = effective
        return effective
    }

    internal fun effectiveEmbarkPool(settings: EmbarkSettings, available: (EmbarkPoolItem) -> Boolean): EmbarkSettings {
        if (settings.mode != SelectionMode.EMBARK_POINTS) return settings
        val eligible = settings.items.filter { it.count in 1..EmbarkPurchaseService.MAX_GRANTED_ITEMS && available(it) }
        require(eligible.any { it.cost in 1..settings.pointQuota && it.maxPurchases > 0 }) {
            "Active Embark catalog has no available purchase within its ${settings.pointQuota}-point budget"
        }
        return settings.copy(items = eligible)
    }

    internal fun configuredSelection(configured: EmbarkSettings, loadKits: () -> List<ClassKit>): SelectionData {
        require(configured.mode != SelectionMode.PROGRESSION)
        val kits = if (configured.mode == SelectionMode.CLASS) loadKits() else emptyList()
        return SelectionData(configured.mode, kits, configured)
    }

    internal fun spawnOnlyFallback(configured: EmbarkSettings): SelectionData =
        SelectionData(SelectionMode.NONE, emptyList(), configured.copy(mode = SelectionMode.NONE))

    internal fun resolveProgression(
        configured: EmbarkSettings,
        allKits: List<ClassKit>,
        policy: ProgressionPolicy
    ): SelectionData {
        require(allKits.map { it.id }.toSet() == canonicalClassIds) {
            "Progression mode requires exactly the canonical class kits $canonicalClassIds"
        }
        val missingEmbarkSpecs = allKits.flatMap { it.items }.map { it.item }.toSet() - configured.items.map { it.item }.toSet()
        require(missingEmbarkSpecs.isEmpty()) {
            "Embark progression catalog is missing class item specs: ${missingEmbarkSpecs.sorted()}"
        }

        require(policy.unlockedClassIds.all(canonicalClassIds::contains)) {
            "World Lifecycle Manager unlocked unknown classes: ${policy.unlockedClassIds - canonicalClassIds}"
        }
        require(policy.embarkBudget in setOf(0, 6, 9, 12, 15, 18)) {
            "World Lifecycle Manager returned invalid Embark budget ${policy.embarkBudget}"
        }
        when (policy.mode) {
            SelectionMode.NONE -> {
                require(policy.unlockedClassIds.isEmpty()) {
                    "Spawn-only onboarding cannot expose unlocked classes"
                }
                require(policy.embarkBudget == 0) {
                    "Spawn-only onboarding cannot expose an Embark budget"
                }
                require(!policy.starterSchematicannon) {
                    "Spawn-only onboarding cannot grant the Schematicannon capstone"
                }
            }
            SelectionMode.CLASS -> {
                require(policy.unlockedClassIds.size in 1 until canonicalClassIds.size) {
                    "Class onboarding requires between one and five unlocked classes"
                }
                require(policy.embarkBudget == 0) {
                    "Class onboarding cannot expose an Embark budget"
                }
                require(!policy.starterSchematicannon) {
                    "Class onboarding cannot grant the Schematicannon capstone"
                }
            }
            SelectionMode.EMBARK_POINTS -> {
                require(policy.unlockedClassIds == canonicalClassIds) {
                    "Embark onboarding requires all canonical classes to be unlocked"
                }
                require(policy.embarkBudget in setOf(6, 9, 12, 15, 18)) {
                    "Embark onboarding requires an active budget tier"
                }
                require(!policy.starterSchematicannon || policy.embarkBudget == 18) {
                    "The Schematicannon capstone requires the maximum Embark budget"
                }
            }
            SelectionMode.PROGRESSION -> error("World Lifecycle Manager cannot return progression as an onboarding mode")
        }
        val effectiveKits = if (policy.mode == SelectionMode.CLASS) {
            allKits.filter { it.id in policy.unlockedClassIds }
        } else emptyList()
        val effectiveEmbark = configured.copy(
            mode = policy.mode,
            pointQuota = if (policy.mode == SelectionMode.EMBARK_POINTS) policy.embarkBudget else configured.pointQuota
        )
        return SelectionData(policy.mode, effectiveKits, effectiveEmbark, policy.starterSchematicannon)
    }

    fun getOrLoad(): SelectionData = cached ?: error("Scout Your Spawn selection data was not loaded during server startup")
}
