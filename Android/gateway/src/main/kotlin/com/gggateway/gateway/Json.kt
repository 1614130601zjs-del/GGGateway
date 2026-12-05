package com.gggateway.gateway

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest

internal val gatewayJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }

internal open class StoredEnumSerializer<E : Enum<E>>(
    serialName: String,
    values: List<E>,
    private val fallback: E,
    private val name: (E) -> String = { it.name },
) : KSerializer<E> {
    private val byName = values.associateBy(name)
    override val descriptor = PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: E) = encoder.encodeString(name(value))
    override fun deserialize(decoder: Decoder): E = byName[decoder.decodeString()] ?: fallback
}

internal val JsonElement?.text: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
internal val JsonElement?.integer: Int? get() = (this as? JsonPrimitive)?.intOrNull
internal val JsonElement?.wholeInt: Int?
    get() {
        val primitive = this as? JsonPrimitive ?: return null
        val text = primitive.content.trim()
        if (text.isEmpty() || !strictJsonNumberRegex.matches(text)) return null
        text.toIntOrNull()?.let { return it }
        val value = text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        if (value % 1.0 != 0.0 || value < Int.MIN_VALUE.toDouble() || value > Int.MAX_VALUE.toDouble()) return null
        return value.toInt()
    }
internal val JsonElement?.long: Long? get() = (this as? JsonPrimitive)?.longOrNull
internal val JsonElement?.number: Double? get() = (this as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
internal val JsonElement?.boolean: Boolean? get() = (this as? JsonPrimitive)?.booleanOrNull
internal val JsonElement?.fields: Map<String, JsonElement> get() = (this as? JsonObject).orEmpty()
internal val JsonElement?.items: List<JsonElement> get() = (this as? JsonArray).orEmpty()
internal val JsonElement?.present: JsonElement? get() = takeUnless { it == JsonNull }
internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)
internal operator fun JsonElement?.get(index: Int): JsonElement? = (this as? JsonArray)?.getOrNull(index)
internal fun JsonElement?.at(index: Int): JsonElement? = (this as? JsonArray)?.getOrNull(index)

internal fun value(text: String?) = text?.let(::JsonPrimitive)
internal fun value(number: Number?) = number?.let(::JsonPrimitive)
internal fun value(boolean: Boolean?) = boolean?.let(::JsonPrimitive)
internal fun objectOf(vararg fields: Pair<String, JsonElement?>) = JsonObject(buildMap {
    fields.forEach { (key, field) -> if (field != null) put(key, field) }
})
internal fun wire(vararg fields: Pair<Int, JsonElement?>): JsonArray {
    val last = fields.maxOfOrNull { (index, field) -> if (field.present != null) index else -1 } ?: -1
    val slots = MutableList<JsonElement>(last + 1) { JsonNull }
    for ((index, field) in fields) if (index <= last && field != null) slots[index] = field
    return JsonArray(slots)
}
internal fun wireList(vararg values: JsonElement?) = JsonArray(values.map { it ?: JsonNull })
internal fun parseJson(body: String) = gatewayJson.parseToJsonElement(body.trim().removePrefix(")]}'").trimStart())

private val strictJsonNumberRegex = Regex("""^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$""")

internal fun isValidStrictJsonNumber(primitive: JsonPrimitive): Boolean =
    !primitive.isString && strictJsonNumberRegex.matches(primitive.content) && primitive.doubleOrNull?.isFinite() == true

private fun isValidStrictJson(root: JsonElement): Boolean {
    val stack = ArrayDeque<JsonElement>()
    stack.addLast(root)
    while (stack.isNotEmpty()) {
        when (val element = stack.removeLast()) {
            JsonNull -> Unit
            is JsonPrimitive -> {
                val ok = element.isString ||
                    element.content == "true" ||
                    element.content == "false" ||
                    isValidStrictJsonNumber(element)
                if (!ok) return false
            }
            is JsonArray -> element.forEach(stack::addLast)
            is JsonObject -> element.values.forEach(stack::addLast)
        }
    }
    return true
}

internal fun parseStrictJsonOrNull(body: String): JsonElement? {
    val trimmed = body.trim()
    if (trimmed.isEmpty()) return null
    val parsed = runCatching { gatewayJson.parseToJsonElement(trimmed) }.getOrNull() ?: return null
    return parsed.takeIf(::isValidStrictJson)
}
internal fun String.takeUtf16Safe(limit: Int): String {
    if (length <= limit) return this
    val end = if (limit > 0 && this[limit - 1].isHighSurrogate() && this[limit].isLowSurrogate()) limit - 1 else limit
    return substring(0, end)
}

internal fun shaHex(algorithm: String, text: String): String = MessageDigest.getInstance(algorithm)
    .digest(text.toByteArray())
    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
