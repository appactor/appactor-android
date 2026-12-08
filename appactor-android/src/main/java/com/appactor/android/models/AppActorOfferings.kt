package com.appactor.android.models

public data class AppActorOfferings(
    val current: AppActorOffering? = null,
    val all: Map<String, AppActorOffering> = emptyMap(),
    val productEntitlements: Map<String, List<String>> = emptyMap(),
    val verification: AppActorVerificationResult = AppActorVerificationResult.NotRequested,
) {
    /** Every offering as a list: the current one first, then by [AppActorOffering.offeringKey]. */
    public val allOfferings: List<AppActorOffering>
        get() = all.values.sortedWith(compareBy({ !it.isCurrent }, { it.offeringKey }))

    /** Lookup by [AppActorOffering.offeringKey] (or fallback to server [AppActorOffering.id]). */
    public fun offering(id: String): AppActorOffering? = getOffering(id)

    /**
     * Returns the offering with the given [AppActorOffering.offeringKey] (or fallback server `id`), or `null`.
     *
     * ```kotlin
     * val onboarding = offerings.getOffering("onboarding")
     * ```
     */
    public fun getOffering(offeringKey: String): AppActorOffering? =
        all[offeringKey] ?: all.values.firstOrNull { it.offeringKey == offeringKey || it.id == offeringKey }

    /** `offerings["onboarding"]` — same as [getOffering]. */
    public operator fun get(offeringKey: String): AppActorOffering? = getOffering(offeringKey)
}
