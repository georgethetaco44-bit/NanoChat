package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import java.util.Locale

data class ConversionResult(
    val inputValue: Double,
    val fromUnit: String,
    val outputValue: Double,
    val toUnit: String,
    val dimension: String,
)

/** Converts values between common units across length, mass, temperature, volume, area, speed, data, and time. */
class UnitConverterTool : NanoTool {

    override val declaration = FunctionDeclaration(
        NAME,
        "Convert a numeric value between units of length (mm, cm, m, km, in, ft, yd, mi), mass (mg, g, kg, oz, lb, ton), temperature (c, f, k), volume (ml, l, tsp, tbsp, cup, fl_oz, pt, qt, gal), area (sqm, sqkm, sqft, acre, ha), speed (mps, kph, mph, knot), data (b, kb, mb, gb, tb, kib, mib, gib), and time (ms, s, min, hr, day, wk).",
        FunctionSchema(
            FunctionType.OBJECT,
            null,
            mapOf(
                "value" to FunctionSchema(FunctionType.NUMBER, "The numeric value to convert"),
                "from_unit" to FunctionSchema(FunctionType.STRING, "Source unit, e.g. 'km', 'lb', 'c', 'mph'"),
                "to_unit" to FunctionSchema(FunctionType.STRING, "Target unit, e.g. 'mi', 'kg', 'f', 'kph'"),
            ),
            listOf("value", "from_unit", "to_unit"),
        ),
    )

    override val guidanceLine: String =
        "Call $NAME to convert measurements across length, mass, temperature, volume, area, speed, data size, or time."

    override fun activityLabel(args: Map<String, FunctionArgValue>): String {
        val from = args.stringArg("from_unit")?.trim().orEmpty()
        val to = args.stringArg("to_unit")?.trim().orEmpty()
        return if (from.isNotEmpty() && to.isNotEmpty()) {
            "Converting $from to $to"
        } else {
            "Converting units"
        }
    }

    override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
        val value = args.doubleArg("value")
            ?: return ToolOutput(mapOf("error" to "Missing or invalid numeric parameter 'value'."))
        val from = args.stringArg("from_unit")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolOutput(mapOf("error" to "Missing required parameter 'from_unit'."))
        val to = args.stringArg("to_unit")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolOutput(mapOf("error" to "Missing required parameter 'to_unit'."))

        return try {
            val res = convert(value, from, to)
            ToolOutput(
                mapOf(
                    "input_value" to res.inputValue,
                    "from_unit" to res.fromUnit,
                    "output_value" to res.outputValue,
                    "to_unit" to res.toUnit,
                    "dimension" to res.dimension,
                ),
            )
        } catch (e: IllegalArgumentException) {
            ToolOutput(mapOf("error" to (e.message ?: "Unit conversion failed.")))
        }
    }

    fun convert(value: Double, fromUnit: String, toUnit: String): ConversionResult =
        Companion.convert(value, fromUnit, toUnit)

    private sealed class UnitDef(val canonical: String, val dimension: String) {
        class Linear(canonical: String, dimension: String, val toBaseFactor: Double) : UnitDef(canonical, dimension)
        class Temp(canonical: String) : UnitDef(canonical, "temperature")
    }

    companion object {
        const val NAME = "convertUnits"
        private val WHITESPACE = Regex("\\s+")

        private val UNITS: Map<String, UnitDef> = buildMap {
            fun linear(canonical: String, dimension: String, factor: Double, vararg aliases: String) {
                val def = UnitDef.Linear(canonical, dimension, factor)
                put(canonical, def)
                for (a in aliases) put(a, def)
            }

            fun temp(canonical: String, vararg aliases: String) {
                val def = UnitDef.Temp(canonical)
                put(canonical, def)
                for (a in aliases) put(a, def)
            }

            // Length (base: m)
            linear("mm", "length", 0.001, "millimeter", "millimeters", "millimetre", "millimetres", "mms")
            linear("cm", "length", 0.01, "centimeter", "centimeters", "centimetre", "centimetres", "cms")
            linear("m", "length", 1.0, "meter", "meters", "metre", "metres")
            linear("km", "length", 1000.0, "kilometer", "kilometers", "kilometre", "kilometres", "kms")
            linear("in", "length", 0.0254, "inch", "inches", "ins")
            linear("ft", "length", 0.3048, "foot", "feet")
            linear("yd", "length", 0.9144, "yard", "yards", "yds")
            linear("mi", "length", 1609.344, "mile", "miles")

            // Mass / Weight (base: g)
            linear("mg", "mass", 0.001, "milligram", "milligrams", "mgs")
            linear("g", "mass", 1.0, "gram", "grams", "gm", "gms")
            linear("kg", "mass", 1000.0, "kilogram", "kilograms", "kgs", "kilo", "kilos")
            linear("oz", "mass", 28.349523125, "ounce", "ounces")
            linear("lb", "mass", 453.59237, "lbs", "pound", "pounds")
            linear("ton", "mass", 907_184.74, "tons", "short ton", "short tons", "short_ton")
            linear("tonne", "mass", 1_000_000.0, "tonnes", "metric ton", "metric tons", "metric_ton")

            // Temperature
            temp("c", "celsius", "centigrade", "degc", "deg c", "°c")
            temp("f", "fahrenheit", "degf", "deg f", "°f")
            temp("k", "kelvin", "degk", "deg k", "°k")

            // Volume (base: ml, US customary)
            linear("ml", "volume", 1.0, "milliliter", "milliliters", "millilitre", "millilitres")
            linear("l", "volume", 1000.0, "liter", "liters", "litre", "litres")
            linear("tsp", "volume", 4.92892159375, "teaspoon", "teaspoons", "tsps")
            linear("tbsp", "volume", 14.78676478125, "tablespoon", "tablespoons", "tbsps")
            linear("fl_oz", "volume", 29.5735295625, "fl oz", "fl-oz", "floz", "fluid ounce", "fluid ounces")
            linear("cup", "volume", 236.5882365, "cups")
            linear("pt", "volume", 473.176473, "pint", "pints", "pts")
            linear("qt", "volume", 946.352946, "quart", "quarts", "qts")
            linear("gal", "volume", 3785.411784, "gallon", "gallons", "gals")

            // Area (base: sqm)
            linear("sqm", "area", 1.0, "sq m", "sq_m", "m2", "m^2", "m²", "square meter", "square meters", "square metre", "square metres")
            linear("sqkm", "area", 1_000_000.0, "sq km", "sq_km", "km2", "km^2", "km²", "square kilometer", "square kilometers", "square kilometre", "square kilometres")
            linear("sqft", "area", 0.09290304, "sq ft", "sq_ft", "ft2", "ft^2", "ft²", "square foot", "square feet")
            linear("acre", "area", 4046.8564224, "acres")
            linear("ha", "area", 10_000.0, "hectare", "hectares")

            // Speed (base: mps)
            linear("mps", "speed", 1.0, "m/s", "meter/s", "meters/s", "meter per second", "meters per second")
            linear("kph", "speed", 1.0 / 3.6, "km/h", "km/hr", "kmh", "kmph", "kilometer per hour", "kilometers per hour", "kilometre per hour", "kilometres per hour")
            linear("mph", "speed", 0.44704, "mi/h", "mi/hr", "mile per hour", "miles per hour")
            linear("knot", "speed", 1852.0 / 3600.0, "knots", "kt", "kts")

            // Data (base: b = byte)
            linear("b", "data", 1.0, "byte", "bytes")
            linear("kb", "data", 1000.0, "kilobyte", "kilobytes")
            linear("mb", "data", 1_000_000.0, "megabyte", "megabytes")
            linear("gb", "data", 1_000_000_000.0, "gigabyte", "gigabytes")
            linear("tb", "data", 1_000_000_000_000.0, "terabyte", "terabytes")
            linear("kib", "data", 1024.0, "kibibyte", "kibibytes")
            linear("mib", "data", 1_048_576.0, "mebibyte", "mebibytes")
            linear("gib", "data", 1_073_741_824.0, "gibibyte", "gibibytes")
            linear("tib", "data", 1_099_511_627_776.0, "tebibyte", "tebibytes")

            // Time (base: s)
            linear("ms", "time", 0.001, "millisecond", "milliseconds")
            linear("s", "time", 1.0, "sec", "secs", "second", "seconds")
            linear("min", "time", 60.0, "mins", "minute", "minutes")
            linear("hr", "time", 3600.0, "h", "hrs", "hour", "hours")
            linear("day", "time", 86_400.0, "d", "days")
            linear("wk", "time", 604_800.0, "w", "wks", "week", "weeks")
        }

        /** Converts [value] from [fromUnit] to [toUnit], throwing [IllegalArgumentException] on invalid units or mismatched dimensions. */
        fun convert(value: Double, fromUnit: String, toUnit: String): ConversionResult {
            if (!value.isFinite()) {
                throw IllegalArgumentException("Value must be a finite number")
            }
            val fromDef = resolveUnit(fromUnit)
                ?: throw IllegalArgumentException("Unknown unit '$fromUnit'")
            val toDef = resolveUnit(toUnit)
                ?: throw IllegalArgumentException("Unknown unit '$toUnit'")
            if (fromDef.dimension != toDef.dimension) {
                throw IllegalArgumentException(
                    "Cannot convert ${fromDef.dimension} ('${fromDef.canonical}') to ${toDef.dimension} ('${toDef.canonical}')",
                )
            }
            val out = if (fromDef.canonical == toDef.canonical) {
                value
            } else {
                when {
                    fromDef is UnitDef.Linear && toDef is UnitDef.Linear ->
                        (value * fromDef.toBaseFactor) / toDef.toBaseFactor
                    fromDef is UnitDef.Temp && toDef is UnitDef.Temp ->
                        convertTemperature(value, fromDef.canonical, toDef.canonical)
                    else -> error("Unreachable unit combination")
                }
            }
            if (!out.isFinite()) {
                throw IllegalArgumentException("Converted value is out of range")
            }
            val normalizedOut = if (out == 0.0) 0.0 else out
            return ConversionResult(
                inputValue = if (value == 0.0) 0.0 else value,
                fromUnit = fromDef.canonical,
                outputValue = normalizedOut,
                toUnit = toDef.canonical,
                dimension = fromDef.dimension,
            )
        }

        private fun resolveUnit(raw: String): UnitDef? {
            val norm = raw.trim().lowercase(Locale.ROOT).replace(WHITESPACE, " ")
            if (norm.isEmpty()) return null
            return UNITS[norm] ?: UNITS[norm.replace('_', ' ')]
        }

        private fun convertTemperature(value: Double, from: String, to: String): Double {
            val celsius = when (from) {
                "c" -> value
                "f" -> (value - 32.0) * 5.0 / 9.0
                "k" -> value - 273.15
                else -> error("Unknown temp unit $from")
            }
            return when (to) {
                "c" -> celsius
                "f" -> celsius * 9.0 / 5.0 + 32.0
                "k" -> celsius + 273.15
                else -> error("Unknown temp unit $to")
            }
        }
    }
}
