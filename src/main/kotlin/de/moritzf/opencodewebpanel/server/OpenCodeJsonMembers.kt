package de.moritzf.opencodewebpanel.server

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness

// Null-safe accessors for optional members of loosely-shaped OpenCode JSON: a member that
// is absent or of an unexpected type reads as null instead of throwing.

internal fun JsonObject.stringMember(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

internal fun JsonObject.longMember(name: String): Long? =
    get(name)
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
        ?.asString
        ?.toLongOrNull()

internal fun JsonObject.booleanMember(name: String): Boolean? =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

internal fun JsonObject.objectMember(name: String): JsonObject? =
    get(name)?.takeIf { it.isJsonObject }?.asJsonObject

// Wire responses can authorize automatic writes. JsonParser.parseString accepts JavaScript
// literals and comments even when the expected response is JSON.
private val wireJson = GsonBuilder().setStrictness(Strictness.STRICT).create()

internal fun parseWireJson(text: String): JsonElement? {
    if (text.isBlank()) return null
    return runCatching { wireJson.fromJson(text, JsonElement::class.java) }.getOrNull()
}

internal fun parseJsonObject(text: String): JsonObject? =
    parseWireJson(text)?.takeIf { it.isJsonObject }?.asJsonObject

internal fun parseJsonArray(text: String): JsonArray? =
    parseWireJson(text)?.takeIf { it.isJsonArray }?.asJsonArray
