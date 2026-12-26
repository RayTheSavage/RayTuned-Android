package com.raytunes.params

import com.raytunes.vehicle.Platform

/**
 * Pure helpers for choosing which logging parameters are exposed in the UI and how a saved
 * live/logging layout is migrated and defaulted on connect or reset.
 */
object LoggingLayout {

    private val TURBO_ONLY_KEYWORDS = listOf("boost", "wastegate", "wgdc")

    /**
     * When the connected ECU exposes SUBUDS RAM parameters, expose ONLY those SUBUDS parameters
     * so OBD-II, Derived, and Mode 22 clutter are hidden from the Live and Logging screens.
     * When no SUBUDS parameters exist (e.g. Simulator, non-Subaru, or an unmapped ROM), return
     * [allAvailable] unchanged as fallback.
     */
    fun filterLoggingParams(allAvailable: List<Parameter>): List<Parameter> {
        val subUds = allAvailable.filter { it.source is ParamSource.SubUds }
        return subUds.ifEmpty { allAvailable }
    }

    /**
     * Default parameter IDs for a fresh connection or "Reset to default layout".
     * On naturally aspirated BRZ / FR-S / 86 / GR86 platforms, turbo-only defaults (boost/WGDC)
     * are excluded so the cockpit starts clean with NA tuning channels.
     */
    fun defaultLayout(available: List<Parameter>, platform: Platform? = null): List<String> {
        val isNaBrz = platform == Platform.BRZ_GEN1 || platform == Platform.BRZ_GEN2
        val availableIds = available.map { it.id }.toSet()
        val defaultCandidates = available.filter { p ->
            p.defaultOn && (!isNaBrz || TURBO_ONLY_KEYWORDS.none { kw -> p.name.lowercase().contains(kw) })
        }
        val defaults = SubUdsDefinitions.preferSubuds(
            defaultCandidates.map { it.id },
            availableIds,
        )
        return defaults.ifEmpty { available.take(6).map { it.id } }
    }

    /**
     * Resolve the active parameter order for [available] given a previously saved [savedOrder].
     * Legacy OBD/SSM IDs are migrated to their SUBUDS twins BEFORE filtering to [available], so
     * existing users keep migrated SUBUDS gauges while non-SUBUDS items (like OBD Oil Temp or
     * Mode 22 DIDs) are silently dropped. Once a user has a saved custom layout, removed channels
     * stay removed until they explicitly tap "Reset to default".
     */
    fun resolveLayout(
        available: List<Parameter>,
        savedOrder: List<String>,
        platform: Platform? = null,
    ): List<String> {
        val availableIds = available.map { it.id }.toSet()
        val saved = SubUdsDefinitions.preferSubuds(savedOrder, availableIds).filter { it in availableIds }
        return saved.ifEmpty { defaultLayout(available, platform) }
    }
}
