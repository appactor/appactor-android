package com.appactor.android.models

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

public sealed class AppActorAttributeValue {
    internal abstract fun toJsonElement(): JsonElement

    public data class StringValue(public val value: String) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonPrimitive(value)
    }

    public data class NumberValue(public val value: Double) : AppActorAttributeValue() {
        init {
            require(value.isFinite()) { "Attribute number value must be finite." }
        }

        override fun toJsonElement(): JsonElement = JsonPrimitive(value)
    }

    public data class BooleanValue(public val value: Boolean) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonPrimitive(value)
    }

    public data class DateValue(public val value: Date) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonObject(
            mapOf(
                "value" to JsonPrimitive(AppActorIso8601.format(value)),
                "valueType" to JsonPrimitive("date"),
            ),
        )
    }

    public data class StringArrayValue(public val value: List<String>) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonArray(value.map(::JsonPrimitive))
    }

    public data class NumberArrayValue(public val value: List<Double>) : AppActorAttributeValue() {
        init {
            require(value.all(Double::isFinite)) { "Attribute number array values must be finite." }
        }

        override fun toJsonElement(): JsonElement = JsonArray(value.map(::JsonPrimitive))
    }

    public data class BooleanArrayValue(public val value: List<Boolean>) : AppActorAttributeValue() {
        override fun toJsonElement(): JsonElement = JsonArray(value.map(::JsonPrimitive))
    }

    /**
     * The value as sent in an attribute PATCH. The backend infers an array's type from its items,
     * so an empty array would be taken as string_array and fix the key's app-wide definition to
     * that. Number and boolean arrays therefore state their type.
     */
    internal fun toAttributePatchElement(): JsonElement {
        val valueType = when (this) {
            is NumberArrayValue -> "number_array"
            is BooleanArrayValue -> "boolean_array"
            else -> return toJsonElement()
        }
        return JsonObject(mapOf("value" to toJsonElement(), "valueType" to JsonPrimitive(valueType)))
    }

    public companion object {
        @JvmStatic
        public fun string(value: String): AppActorAttributeValue = StringValue(value)

        @JvmStatic
        public fun number(value: Double): AppActorAttributeValue = NumberValue(value)

        @JvmStatic
        public fun number(value: Int): AppActorAttributeValue = NumberValue(value.toDouble())

        @JvmStatic
        public fun bool(value: Boolean): AppActorAttributeValue = BooleanValue(value)

        @JvmStatic
        public fun date(value: Date): AppActorAttributeValue = DateValue(value)

        @JvmStatic
        public fun stringArray(value: List<String>): AppActorAttributeValue = StringArrayValue(value)

        @JvmStatic
        public fun numberArray(value: List<Double>): AppActorAttributeValue = NumberArrayValue(value)

        @JvmStatic
        public fun boolArray(value: List<Boolean>): AppActorAttributeValue = BooleanArrayValue(value)
    }
}

public enum class AppActorIntegrationIdentifier(public val wireValue: String) {
    AppsFlyerId("appsflyer_id"),
    AdjustId("adjust_adid"),
    BranchId("branch_id"),
    FirebaseAppInstanceId("firebase_app_instance_id"),
    AmplitudeUserId("amplitude_user_id"),
    AmplitudeDeviceId("amplitude_device_id"),
    MixpanelDistinctId("mixpanel_distinct_id"),
    FacebookAnonymousId("fb_anon_id"),
    OneSignalId("onesignal_id"),
    PostHogDistinctId("posthog_distinct_id"),
    SegmentAnonymousId("segment_anonymous_id"),
    SegmentUserId("segment_user_id"),
    BrazeExternalId("braze_external_id"),
    CustomerIoId("customer_io_id"),
    CleverTapId("clevertap_id"),
    MParticleId("mparticle_id"),
    IterableUserId("iterable_user_id"),
    StatsigUserId("statsig_user_id"),
    OneSignalExternalId("onesignal_external_id"),
    IntercomUserId("intercom_user_id"),
    AirshipChannelId("airship_channel_id"),
    AirshipNamedUserId("airship_named_user_id"),
    SingularId("singular_id"),
    TenjinId("tenjin_id"),
    AirbridgeDeviceId("airbridge_device_id"),
    KochavaDeviceId("kochava_device_id"),
    Fbp("fbp"),
    Fbc("fbc"),
    FbLoginId("fb_login_id"),
    Ttclid("ttclid"),
    Ttp("ttp"),
    TikTokExternalId("tiktok_external_id"),
    Gclid("gclid"),
    Gbraid("gbraid"),
    Wbraid("wbraid"),
    ScClickId("sc_click_id"),
    ScCookie1("sc_cookie1"),
    GaClientId("ga_client_id"),
    Idfa("idfa"),
    Idfv("idfv"),
    GpsAdid("gps_adid"),
    AppSetId("app_set_id"),
    AppMetricaProfileId("appmetrica_profile_id"),
    AppMetricaDeviceId("appmetrica_device_id"),
    CleverTapObjectId("clevertap_object_id"),
    CleverTapIdentity("clevertap_identity"),
    MParticleMpid("mpid"),
    AppsFlyerCustomerUserId("appsflyer_customer_user_id"),
    BrazeId("braze_id"),
    BrazeAlias("braze_alias"),
    CustomerIoCioId("cio_id"),
    FireAdid("fire_adid"),
    AndroidId("android_id"),
}

public data class AppActorAttribution(
    public val provider: String,
    public val network: String? = null,
    public val campaign: String? = null,
    public val adGroup: String? = null,
    public val ad: String? = null,
    public val creative: String? = null,
    public val keyword: String? = null,
    public val source: String? = null,
    public val medium: String? = null,
    public val clickId: String? = null,
    public val identifiers: Map<String, String> = emptyMap(),
    public val metadata: Map<String, AppActorAttributeValue> = emptyMap(),
    public val observedAt: Date? = null,
    public val status: String? = null,
    public val providerName: String? = null,
    public val campaignId: String? = null,
    public val campaignName: String? = null,
    public val adGroupId: String? = null,
    public val adGroupName: String? = null,
    public val adId: String? = null,
    public val adName: String? = null,
    public val creativeId: String? = null,
    public val creativeName: String? = null,
    public val keywordId: String? = null,
    public val attributedAt: Date? = null,
) {
    init {
        AppActorAttributesValidation.validateAttributionProvider(provider)
        listOf(
            "network" to network,
            "campaign" to campaign,
            "ad_group" to adGroup,
            "ad" to ad,
            "creative" to creative,
            "keyword" to keyword,
            "source" to source,
            "medium" to medium,
            "click_id" to clickId,
            "status" to status,
            "provider_name" to providerName,
            "campaign_id" to campaignId,
            "campaign_name" to campaignName,
            "ad_group_id" to adGroupId,
            "ad_group_name" to adGroupName,
            "ad_id" to adId,
            "ad_name" to adName,
            "creative_id" to creativeId,
            "creative_name" to creativeName,
            "keyword_id" to keywordId,
        ).forEach { (field, value) ->
            AppActorAttributesValidation.validateAttributionString(field = field, value = value)
        }
        identifiers.forEach { (key, value) ->
            AppActorAttributesValidation.validateIntegrationIdentifierType(key)
            AppActorAttributesValidation.validateIntegrationIdentifierValue(value)
        }
        metadata.forEach { (key, value) ->
            AppActorAttributesValidation.normalizeCustomKey(key)
            AppActorAttributesValidation.validateValue(value)
        }
    }
}

internal object AppActorAttributeReservedKeys {
    const val email = "\$email"
    const val displayName = "\$displayName"
    const val phoneNumber = "\$phoneNumber"
    const val apnsToken = "\$apnsToken"
    const val fcmToken = "\$fcmToken"
    const val idfv = "\$idfv"
    const val idfa = "\$idfa"
    const val bundleId = "\$bundleId"
    const val locale = "\$locale"
    const val timezone = "\$timezone"
    const val platform = "\$platform"
    const val platformFlavor = "\$platformFlavor"
    const val platformVersion = "\$platformVersion"
    const val deviceModel = "\$deviceModel"
    const val osVersion = "\$osVersion"
    const val sdkVersion = "\$sdkVersion"
    const val appVersion = "\$appVersion"
    const val manufacturer = "\$manufacturer"
    const val osBuild = "\$osBuild"
    const val osApiLevel = "\$osApiLevel"
    const val limitAdTracking = "\$limitAdTracking"
    const val tcString = "\$tcString"
    const val adUserData = "\$adUserData"
    const val adPersonalization = "\$adPersonalization"
    const val appBuild = "\$appBuild"
    const val storefrontCountry = "\$storefrontCountry"
    const val ipCountry = "\$ipCountry"
    const val localeCountry = "\$localeCountry"
    const val attConsentStatus = "\$attConsentStatus"
    const val appsflyerId = "\$appsflyerId"
    const val adjustId = "\$adjustId"
    const val branchId = "\$branchId"
    const val firebaseAppInstanceId = "\$firebaseAppInstanceId"
    const val onesignalId = "\$onesignalId"
    const val airshipChannelId = "\$airshipChannelId"
    const val amplitudeId = "\$amplitudeId"
    const val mixpanelDistinctId = "\$mixpanelDistinctId"
    const val posthogDistinctId = "\$posthogDistinctId"
    const val customerioId = "\$customerioId"

    val all: Set<String> = setOf(
        email,
        displayName,
        phoneNumber,
        apnsToken,
        fcmToken,
        idfv,
        idfa,
        bundleId,
        locale,
        timezone,
        platform,
        platformFlavor,
        platformVersion,
        deviceModel,
        osVersion,
        sdkVersion,
        appVersion,
        appBuild,
        manufacturer,
        osBuild,
        osApiLevel,
        limitAdTracking,
        tcString,
        adUserData,
        adPersonalization,
        storefrontCountry,
        ipCountry,
        localeCountry,
        attConsentStatus,
        appsflyerId,
        adjustId,
        branchId,
        firebaseAppInstanceId,
        onesignalId,
        airshipChannelId,
        amplitudeId,
        mixpanelDistinctId,
        posthogDistinctId,
        customerioId,
    )
}

internal object AppActorAttributesValidation {
    private const val maxKeyLength = 64
    private const val maxStringLength = 1_024
    private const val maxArrayLength = 20
    private val keyRegex = Regex("^[A-Za-z0-9_.:-]+$")
    private val legacyProfileCurrentAliases = setOf(
        "appVersion",
        "appBuild",
        "sdkVersion",
        "platform",
        "platformFlavor",
        "platformVersion",
        "osVersion",
        "deviceModel",
        "bundleId",
        "locale",
        "timezone",
        "storefrontCountry",
        "ipCountry",
        "localeCountry",
        "attConsentStatus",
        "deviceLocale",
        "userCountry",
        "userCountrySource",
    )

    fun normalizeCustomKey(key: String): String {
        val normalized = key.trim()
        require(normalized.isNotEmpty()) { "Attribute key must not be blank." }
        require(normalized.length <= maxKeyLength) { "Attribute key must be at most $maxKeyLength characters." }
        require(keyRegex.matches(normalized)) {
            "Attribute key may only contain letters, numbers, underscore, dot, colon, or dash."
        }
        require(!normalized.startsWith("$")) {
            "Custom attribute keys must not start with '$'. Use the reserved helper APIs instead."
        }
        require(!normalized.startsWith("appactor.", ignoreCase = true)) {
            "Custom attribute keys must not start with 'appactor.'."
        }
        require(!normalized.startsWith("integration.", ignoreCase = true)) {
            "Custom attribute keys must not start with 'integration.'. Use setIntegrationIdentifier() instead."
        }
        require(!legacyProfileCurrentAliases.contains(normalized)) {
            "Custom attribute key '$normalized' is reserved for AppActor's automatic profile context. Use the reserved '$' helper key instead."
        }
        return normalized
    }

    fun normalizeReservedKey(key: String): String {
        val normalized = key.trim()
        require(normalized.startsWith("$")) { "Reserved attribute keys must start with '$'." }
        require(normalized.length <= maxKeyLength) { "Attribute key must be at most $maxKeyLength characters." }
        require(AppActorAttributeReservedKeys.all.contains(normalized)) {
            "Unknown reserved attribute key '$normalized'."
        }
        return normalized
    }

    fun normalizeIntegrationIdentifierType(type: String): String {
        val normalized = type.trim()
        validateIntegrationIdentifierType(normalized)
        return advertisingIdentifier(normalized)?.wireValue ?: normalized
    }

    // The backend accepts camel case and several separators in addition to snake case.
    // Keep Adjust's "adjust_adid" and campaign "ad_id" distinct from device ad IDs.
    fun advertisingIdentifier(type: String): AppActorIntegrationIdentifier? =
        when (type.trim().lowercase().filterNot { it in "_.:-" || it.isWhitespace() }) {
            "gpsadid", "gaid", "aaid", "aifa", "googleaid", "advertisingid", "androidadid" ->
                AppActorIntegrationIdentifier.GpsAdid
            "fireadid", "amid", "amazonadid" -> AppActorIntegrationIdentifier.FireAdid
            "idfa", "iosifa", "ifa" -> AppActorIntegrationIdentifier.Idfa
            else -> null
        }

    // The attribution parser excludes the ambiguous Adjust alias and push tokens.
    fun isSafeAttributionKey(type: String): Boolean {
        if (advertisingIdentifier(type) != null) return false
        val key = type.trim().lowercase().filterNot { it in "_.:-" }
        return key != "fcmtoken" && (key != "adid" || type == "adId" || type == "ad_id")
    }

    fun validateIntegrationIdentifierType(type: String) {
        require(type.isNotBlank()) { "Integration identifier type must not be blank." }
        require(type.length <= maxKeyLength) { "Integration identifier type must be at most $maxKeyLength characters." }
        require(keyRegex.matches(type)) {
            "Integration identifier type may only contain letters, numbers, underscore, dot, colon, or dash."
        }
        require(!type.startsWith("$")) { "Integration identifier type must not start with '$'." }
        require(!type.startsWith("appactor.", ignoreCase = true)) {
            "Integration identifier type must not start with 'appactor.'."
        }
    }

    fun validateIntegrationIdentifierValue(value: String) {
        require(value.trim() == value && value.isNotEmpty()) {
            "Integration identifier value must not be empty or padded with whitespace."
        }
        require(value.toByteArray(Charsets.UTF_8).size <= maxStringLength) {
            "Integration identifier value must be at most $maxStringLength bytes."
        }
    }

    fun validateAttributionProvider(value: String) {
        validateAttributionString(field = "provider", value = value, maxBytes = maxKeyLength)
    }

    fun validateAttributionString(
        field: String,
        value: String?,
        maxBytes: Int = maxStringLength,
    ) {
        if (value == null) return
        require(value.trim() == value && value.isNotEmpty()) {
            "Attribution field '$field' must not be empty or padded with whitespace."
        }
        require(value.toByteArray(Charsets.UTF_8).size <= maxBytes) {
            "Attribution field '$field' must be at most $maxBytes bytes."
        }
    }

    fun validateValue(value: AppActorAttributeValue) {
        when (value) {
            is AppActorAttributeValue.StringValue -> validateString(value.value)
            is AppActorAttributeValue.NumberValue -> Unit
            is AppActorAttributeValue.BooleanValue -> Unit
            is AppActorAttributeValue.DateValue -> Unit
            is AppActorAttributeValue.StringArrayValue -> {
                validateArraySize(value.value.size)
                value.value.forEach(::validateString)
            }
            is AppActorAttributeValue.NumberArrayValue -> validateArraySize(value.value.size)
            is AppActorAttributeValue.BooleanArrayValue -> validateArraySize(value.value.size)
        }
    }

    fun validateEmail(value: String) {
        val normalized = value.trim()
        require(normalized == value && value.isNotEmpty()) {
            "Email must not be empty or padded with whitespace."
        }
        require(value.toByteArray(Charsets.UTF_8).size <= 320) {
            "Email must be at most 320 bytes."
        }
        require(Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$").matches(value)) {
            "Email must be a valid email address."
        }
    }

    fun validatePhoneNumber(value: String) {
        val normalized = value.trim()
        require(normalized == value && value.isNotEmpty()) {
            "Phone number must not be empty or padded with whitespace."
        }
        require(value.toByteArray(Charsets.UTF_8).size <= 64) {
            "Phone number must be at most 64 bytes."
        }
        require(value.count(Char::isDigit) >= 3) {
            "Phone number must contain at least 3 digits."
        }
        require(Regex("^[+0-9().\\-\\s]+$").matches(value)) {
            "Phone number contains unsupported characters."
        }
    }

    private fun validateString(value: String) {
        require(value.toByteArray(Charsets.UTF_8).size <= maxStringLength) {
            "Attribute string values must be at most $maxStringLength bytes."
        }
    }

    private fun validateArraySize(size: Int) {
        require(size <= maxArrayLength) { "Attribute arrays must contain at most $maxArrayLength values." }
    }
}

internal object AppActorIso8601 {
    // Always prints milliseconds, unlike Instant.toString(). Immutable, so shared across threads.
    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .withZone(ZoneOffset.UTC)

    // From the millis, not Date#toInstant, which a java.sql.Date an app passes always throws from.
    fun format(date: Date): String = formatter.format(Instant.ofEpochMilli(date.time))
}
