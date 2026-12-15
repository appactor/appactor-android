package com.appactor.android.managers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class AttributionUrlContractTests {
    @Test
    fun hybridUrlVectorsMatchNativeAttribution() {
        val contract = Json.parseToJsonElement(File("../contract/bridge.json").readText()).jsonObject
        for (entry in contract.getValue("urls").jsonArray) {
            val row = entry.jsonObject
            val prefix = row.getValue("url").jsonPrimitive.content
            val url = prefix + "x".repeat(row.getValue("pad").jsonPrimitive.content.toInt())
            val fields = AttributionUrl.parse(url)
            assertEquals(prefix, row.getValue("accepted").jsonPrimitive.content.toBooleanStrict(), fields.isNotEmpty())
            val attribution = AttributionUrl.attribution(fields)
            assertEquals(prefix, row.getValue("clickId").jsonPrimitive.contentOrNull, attribution.clickId)
            assertEquals(prefix, row.getValue("campaign").jsonPrimitive.contentOrNull, attribution.campaign)
        }
    }
}
