package site.varnir.sdk

import com.google.gson.JsonElement
import com.google.gson.JsonObject as GsonObject
import com.google.gson.JsonPrimitive

/**
 * Reading ledger documents defensively.
 *
 * Ledger state is a document, not a schema. A field can be absent on an older
 * stream, present-but-null, or a string where a later revision writes a number.
 * These helpers return a usable default rather than throwing, so one unexpected
 * field cannot fail a whole balance read - the amounts are still correct
 * without it, and a caller would rather see an exact raw balance than an
 * exception.
 *
 * This permissiveness stops at the money path: [Amounts] is strict precisely
 * because a wrong number there is a wrong payment.
 */
internal object Json {

    private val EMPTY = GsonObject()

    fun obj(parent: JsonElement?, name: String): GsonObject {
        if (parent == null || !parent.isJsonObject) return EMPTY
        val value = parent.asJsonObject.get(name) ?: return EMPTY
        return if (value.isJsonObject) value.asJsonObject else EMPTY
    }

    fun array(parent: JsonElement?, name: String): List<JsonElement> {
        if (parent == null || !parent.isJsonObject) return emptyList()
        val value = parent.asJsonObject.get(name) ?: return emptyList()
        return if (value.isJsonArray) value.asJsonArray.toList() else emptyList()
    }

    /** A string property, or null when absent, null or empty. */
    fun str(parent: JsonElement?, name: String): String? {
        if (parent == null || !parent.isJsonObject) return null
        val value = parent.asJsonObject.get(name) ?: return null
        if (value.isJsonNull) return null
        val text = text(value)
        return text.ifEmpty { null }
    }

    /** An integer property, or 0 when absent or unreadable. */
    fun int(parent: JsonElement?, name: String): Int = nullableInt(parent, name) ?: 0

    /**
     * An integer property, or null when absent - distinct from 0.
     *
     * Decimals in particular must distinguish "not known" from "zero":
     * rendering a balance at the wrong scale is wrong by orders of magnitude,
     * and a balance is exactly the place that must not happen.
     */
    fun nullableInt(parent: JsonElement?, name: String): Int? {
        if (parent == null || !parent.isJsonObject) return null
        val value = parent.asJsonObject.get(name) ?: return null
        if (value.isJsonNull || !value.isJsonPrimitive) return null

        val primitive = value.asJsonPrimitive
        return when {
            primitive.isNumber -> primitive.asInt
            // Stakes and decimals have both been written as strings by
            // different revisions of the contracts.
            primitive.isString -> primitive.asString.toIntOrNull()
            else -> null
        }
    }

    /** True for a real boolean, and for the 0/1 SQLite writes instead of one. */
    fun bool(parent: JsonElement?, name: String): Boolean {
        if (parent == null || !parent.isJsonObject) return false
        val value = parent.asJsonObject.get(name) ?: return false
        if (!value.isJsonPrimitive) return false

        val primitive = value.asJsonPrimitive
        return when {
            primitive.isBoolean -> primitive.asBoolean
            primitive.isNumber -> primitive.asInt != 0
            primitive.isString -> primitive.asString == "1" || primitive.asString == "true"
            else -> false
        }
    }

    /** The scalar rendered as text, whatever kind it is. */
    fun text(value: JsonElement?): String = when {
        value == null || value.isJsonNull -> ""
        value.isJsonPrimitive -> (value as JsonPrimitive).asString
        else -> value.toString()
    }

    /** Every string in a string-array property. */
    fun strings(parent: JsonElement?, name: String): List<String> =
        array(parent, name).map { text(it) }.filter { it.isNotEmpty() }
}
