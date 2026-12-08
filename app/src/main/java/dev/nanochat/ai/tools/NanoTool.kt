package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.WebSource
import java.util.Locale

/** Result returned by executing a [NanoTool]. */
data class ToolOutput(
    val result: Map<String, Any>,
    val sources: List<WebSource> = emptyList(),
    val actionCards: List<ActionCard> = emptyList(),
    val searchQuery: String? = null,
)

/** A native function-calling tool offered to Gemini Nano. */
interface NanoTool {
    val declaration: FunctionDeclaration
    val guidanceLine: String
    fun activityLabel(args: Map<String, FunctionArgValue>): String
    suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput
}

/** Normalizes tool names so legacy snake_case or PascalCase variants still match camelCase tools. */
fun normalizeToolName(raw: String): String =
    raw.trim().replace("_", "").replace("-", "").lowercase(Locale.ROOT)

/** Collection of [NanoTool]s exposed in a generation request. */
class ToolRegistry(val tools: List<NanoTool>) {
    private val byName: Map<String, NanoTool> = tools.associateBy { it.declaration.name }
    private val byNormalizedName: Map<String, NanoTool> =
        tools.associateBy { normalizeToolName(it.declaration.name) }

    fun find(name: String): NanoTool? =
        byName[name] ?: byNormalizedName[normalizeToolName(name)]

    val declarations: List<FunctionDeclaration>
        get() = tools.map { it.declaration }

    val guidanceLines: List<String>
        get() = tools.map { it.guidanceLine }

    val isEmpty: Boolean
        get() = tools.isEmpty()
}

fun Map<String, FunctionArgValue>.stringArg(key: String): String? =
    (this[key] as? FunctionArgValue.StringValue)?.value

fun Map<String, FunctionArgValue>.doubleArg(key: String): Double? =
    when (val arg = this[key]) {
        is FunctionArgValue.DoubleValue -> arg.value.takeIf { it.isFinite() }
        is FunctionArgValue.IntValue -> arg.value.toDouble()
        is FunctionArgValue.LongValue -> arg.value.toDouble()
        is FunctionArgValue.StringValue -> arg.value.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

fun Map<String, FunctionArgValue>.intArg(key: String): Int? =
    when (val arg = this[key]) {
        is FunctionArgValue.IntValue -> arg.value
        is FunctionArgValue.LongValue -> arg.value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        is FunctionArgValue.DoubleValue -> doubleToIntOrNull(arg.value)
        is FunctionArgValue.StringValue -> {
            val trimmed = arg.value.trim()
            trimmed.toIntOrNull() ?: trimmed.toDoubleOrNull()?.let(::doubleToIntOrNull)
        }
        else -> null
    }

fun Map<String, FunctionArgValue>.longArg(key: String): Long? =
    when (val arg = this[key]) {
        is FunctionArgValue.LongValue -> arg.value
        is FunctionArgValue.IntValue -> arg.value.toLong()
        is FunctionArgValue.DoubleValue -> doubleToLongOrNull(arg.value)
        is FunctionArgValue.StringValue -> {
            val trimmed = arg.value.trim()
            trimmed.toLongOrNull() ?: trimmed.toDoubleOrNull()?.let(::doubleToLongOrNull)
        }
        else -> null
    }

fun Map<String, FunctionArgValue>.boolArg(key: String): Boolean? =
    when (val arg = this[key]) {
        is FunctionArgValue.BoolValue -> arg.value
        is FunctionArgValue.StringValue -> when (arg.value.trim().lowercase(Locale.ROOT)) {
            "true" -> true
            "false" -> false
            else -> null
        }
        else -> null
    }

fun Map<String, FunctionArgValue>.listArg(key: String): List<FunctionArgValue>? =
    (this[key] as? FunctionArgValue.ListValue)?.values

fun Map<String, FunctionArgValue>.mapArg(key: String): Map<String, FunctionArgValue>? =
    (this[key] as? FunctionArgValue.MapValue)?.map

fun FunctionArgValue.toPlainValue(): Any? = when (this) {
    is FunctionArgValue.StringValue -> value
    is FunctionArgValue.IntValue -> value
    is FunctionArgValue.LongValue -> value
    is FunctionArgValue.DoubleValue -> value
    is FunctionArgValue.BoolValue -> value
    is FunctionArgValue.ListValue -> values.map { it.toPlainValue() }
    is FunctionArgValue.MapValue -> map.toPlainMap()
}

fun Map<String, FunctionArgValue>.toPlainMap(): Map<String, Any?> =
    entries.associate { (k, v) -> k to v.toPlainValue() }

fun toFunctionArgValue(value: Any?): FunctionArgValue = when (value) {
    is FunctionArgValue -> value
    is String -> FunctionArgValue.StringValue(value)
    is Int -> FunctionArgValue.IntValue(value)
    is Long -> FunctionArgValue.LongValue(value)
    is Float -> {
        val d = value.toDouble()
        FunctionArgValue.DoubleValue(if (d.isFinite()) d else 0.0)
    }
    is Double -> FunctionArgValue.DoubleValue(if (value.isFinite()) value else 0.0)
    is Number -> {
        val d = value.toDouble()
        FunctionArgValue.DoubleValue(if (d.isFinite()) d else 0.0)
    }
    is Boolean -> FunctionArgValue.BoolValue(value)
    is Iterable<*> -> FunctionArgValue.ListValue(value.mapNotNull { elem -> elem?.let(::toFunctionArgValue) })
    is Array<*> -> FunctionArgValue.ListValue(value.mapNotNull { elem -> elem?.let(::toFunctionArgValue) })
    is Map<*, *> -> FunctionArgValue.MapValue(
        value.entries.mapNotNull { (k, v) ->
            val key = k as? String ?: return@mapNotNull null
            v?.let { key to toFunctionArgValue(it) }
        }.toMap(),
    )
    else -> FunctionArgValue.StringValue(value?.toString().orEmpty())
}

fun toFunctionArgValues(args: Map<String, Any?>): Map<String, FunctionArgValue> =
    args.entries.mapNotNull { (k, v) -> v?.let { k to toFunctionArgValue(it) } }.toMap()

private fun doubleToIntOrNull(value: Double): Int? =
    if (value.isFinite() && value % 1.0 == 0.0 && value >= Int.MIN_VALUE.toDouble() && value <= Int.MAX_VALUE.toDouble()) {
        value.toInt()
    } else {
        null
    }

private fun doubleToLongOrNull(value: Double): Long? =
    if (value.isFinite() && value % 1.0 == 0.0 && value >= Long.MIN_VALUE.toDouble() && value < Long.MAX_VALUE.toDouble()) {
        value.toLong()
    } else {
        null
    }
