package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UnitConverterToolTest {
    @Test fun convertsLengthMassAndTimeUnits() {
        assertEquals(1.0, UnitConverterTool.convert(1000.0, "mm", "m").outputValue, 1e-9)
        assertEquals(25.4, UnitConverterTool.convert(10.0, "in", "cm").outputValue, 1e-6)
        assertEquals(3.0, UnitConverterTool.convert(1.0, "yd", "ft").outputValue, 1e-9)
        assertEquals(1.609344, UnitConverterTool.convert(1.0, "mi", "km").outputValue, 1e-9)

        assertEquals(1000.0, UnitConverterTool.convert(1.0, "g", "mg").outputValue, 1e-9)
        assertEquals(16.0, UnitConverterTool.convert(1.0, "lb", "oz").outputValue, 1e-6)
        assertEquals(2000.0, UnitConverterTool.convert(1.0, "ton", "lb").outputValue, 1e-6)

        assertEquals(60_000.0, UnitConverterTool.convert(1.0, "min", "ms").outputValue, 1e-6)
        assertEquals(168.0, UnitConverterTool.convert(1.0, "wk", "hr").outputValue, 1e-6)
        assertEquals(7.0, UnitConverterTool.convert(1.0, "wk", "day").outputValue, 1e-9)
    }

    @Test fun convertsTemperaturesAcrossAllScalesAndAliases() {
        assertEquals(-40.0, UnitConverterTool.convert(-40.0, "c", "f").outputValue, 1e-9)
        assertEquals(32.0, UnitConverterTool.convert(0.0, "celsius", "fahrenheit").outputValue, 1e-9)
        assertEquals(273.15, UnitConverterTool.convert(0.0, "c", "kelvin").outputValue, 1e-9)
        assertEquals(100.0, UnitConverterTool.convert(212.0, "f", "c").outputValue, 1e-9)
        assertEquals(0.0, UnitConverterTool.convert(273.15, "k", "c").outputValue, 1e-9)
        assertEquals(98.6, UnitConverterTool.convert(98.6, "f", "f").outputValue, 1e-9)
    }

    @Test fun convertsVolumeAreaSpeedAndDataUnits() {
        assertEquals(1000.0, UnitConverterTool.convert(1.0, "l", "ml").outputValue, 1e-9)
        assertEquals(3.0, UnitConverterTool.convert(1.0, "tbsp", "tsp").outputValue, 1e-9)
        assertEquals(8.0, UnitConverterTool.convert(1.0, "cup", "fl_oz").outputValue, 1e-9)
        assertEquals(2.0, UnitConverterTool.convert(1.0, "qt", "pt").outputValue, 1e-9)
        assertEquals(4.0, UnitConverterTool.convert(1.0, "gal", "qt").outputValue, 1e-9)

        assertEquals(1.0, UnitConverterTool.convert(1_000_000.0, "sqm", "sqkm").outputValue, 1e-9)
        assertEquals(43_560.0, UnitConverterTool.convert(1.0, "acre", "sqft").outputValue, 1e-4)
        assertEquals(10_000.0, UnitConverterTool.convert(1.0, "ha", "sqm").outputValue, 1e-9)

        assertEquals(36.0, UnitConverterTool.convert(10.0, "mps", "km/h").outputValue, 1e-9)
        assertEquals(60.0, UnitConverterTool.convert(60.0, "mph", "mph").outputValue, 1e-9)
        assertEquals(1.852, UnitConverterTool.convert(1.0, "knot", "kph").outputValue, 1e-6)

        assertEquals(1000.0, UnitConverterTool.convert(1.0, "kb", "b").outputValue, 1e-9)
        assertEquals(1024.0, UnitConverterTool.convert(1.0, "mib", "kib").outputValue, 1e-9)
        assertEquals(1.0, UnitConverterTool.convert(1024.0, "mib", "gib").outputValue, 1e-9)
        assertEquals(1000.0, UnitConverterTool.convert(1.0, "tb", "gb").outputValue, 1e-9)
        assertEquals(1000.0, UnitConverterTool.convert(1.0, "gb", "mb").outputValue, 1e-9)
    }

    @Test fun normalizesCommonPluralAndAliasForms() {
        val len = UnitConverterTool.convert(5.0, "Meters", "Feet")
        assertEquals("m", len.fromUnit)
        assertEquals("ft", len.toUnit)
        assertEquals(5.0 / 0.3048, len.outputValue, 1e-6)

        val mass = UnitConverterTool.convert(10.0, "lbs", "kilograms")
        assertEquals("lb", mass.fromUnit)
        assertEquals("kg", mass.toUnit)
        assertEquals(4.5359237, mass.outputValue, 1e-6)
    }

    @Test fun rejectsIncompatibleDimensionsUnknownUnitsAndNonFiniteValues() {
        val bad = listOf(
            Triple(1.0, "m", "kg"),
            Triple(1.0, "c", "m"),
            Triple(1.0, "l", "sqm"),
            Triple(1.0, "unknown", "m"),
            Triple(1.0, "m", ""),
            Triple(Double.NaN, "m", "km"),
            Triple(Double.POSITIVE_INFINITY, "m", "km"),
        )
        for ((v, from, to) in bad) {
            try {
                UnitConverterTool.convert(v, from, to)
                fail("Expected IllegalArgumentException for $v $from -> $to")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test fun toolExecuteAcceptsNumericArgVariantsAndReportsErrors() = runTest {
        val tool = UnitConverterTool()
        assertEquals("convertUnits", UnitConverterTool.NAME)
        assertEquals("convertUnits", tool.declaration.name)
        assertTrue(tool.guidanceLine.contains("convertUnits"))
        val ok = tool.execute(
            mapOf(
                "value" to FunctionArgValue.IntValue(10),
                "from_unit" to FunctionArgValue.StringValue("km"),
                "to_unit" to FunctionArgValue.StringValue("m"),
            ),
        )
        assertEquals(10_000.0, ok.result["output_value"] as Double, 1e-9)
        assertEquals("length", ok.result["dimension"])

        val err = tool.execute(
            mapOf(
                "value" to FunctionArgValue.DoubleValue(1.0),
                "from_unit" to FunctionArgValue.StringValue("km"),
                "to_unit" to FunctionArgValue.StringValue("kg"),
            ),
        )
        assertTrue(err.result.containsKey("error"))
    }
}
