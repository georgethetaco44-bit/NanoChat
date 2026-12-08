package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.PI

class CalculatorToolTest {
    @Test fun evaluatesArithmeticPrecedenceAndAssociativity() {
        assertEquals(14.0, CalculatorTool.evaluate("2 + 3 * 4"), 1e-9)
        assertEquals(20.0, CalculatorTool.evaluate("(2 + 3) * 4"), 1e-9)
        assertEquals(512.0, CalculatorTool.evaluate("2^3^2"), 1e-9)
        assertEquals(1.0, CalculatorTool.evaluate("10 % 3"), 1e-9)
        assertEquals(2.5, CalculatorTool.evaluate("5 / 2"), 1e-9)
        assertEquals(1000.25, CalculatorTool.evaluate("1e3 + 2.5e-1"), 1e-9)
    }

    @Test fun evaluatesUnaryOperatorsAndScientificFunctions() {
        assertEquals(-4.0, CalculatorTool.evaluate("-2^2"), 1e-9)
        assertEquals(4.0, CalculatorTool.evaluate("(-2)^2"), 1e-9)
        assertEquals(0.25, CalculatorTool.evaluate("2^-2"), 1e-9)
        assertEquals(5.0, CalculatorTool.evaluate("--5"), 1e-9)
        assertEquals(9.0, CalculatorTool.evaluate("sqrt(81)"), 1e-9)
        assertEquals(7.0, CalculatorTool.evaluate("abs(-7)"), 1e-9)
        assertEquals(0.0, CalculatorTool.evaluate("sin(pi)"), 1e-9)
        assertEquals(-1.0, CalculatorTool.evaluate("cos(pi)"), 1e-9)
        assertEquals(1.0, CalculatorTool.evaluate("tan(pi / 4)"), 1e-9)
        assertEquals(2.0, CalculatorTool.evaluate("log(100)"), 1e-9)
        assertEquals(1.0, CalculatorTool.evaluate("ln(e)"), 1e-9)
        assertEquals(4.0, CalculatorTool.evaluate("round(3.6)"), 1e-9)
        assertEquals(3.0, CalculatorTool.evaluate("floor(3.9)"), 1e-9)
        assertEquals(4.0, CalculatorTool.evaluate("ceil(3.1)"), 1e-9)
        assertEquals(2.0, CalculatorTool.evaluate("min(8, 2, 5)"), 1e-9)
        assertEquals(8.0, CalculatorTool.evaluate("max(8, 2, 5)"), 1e-9)
        assertEquals(1024.0, CalculatorTool.evaluate("pow(2, 10)"), 1e-9)
        assertEquals(PI, CalculatorTool.evaluate("PI"), 1e-9)
    }

    @Test fun normalizesNegativeZero() {
        val result = CalculatorTool.evaluate("-0")
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(result))
    }

    @Test fun rejectsInvalidExpressionsAndMathErrors() {
        val bad = listOf(
            "",
            "   ",
            "(1 + 2",
            "1 + 2)",
            "()",
            "1 2",
            "unknown + 1",
            "unknownFunc(2)",
            "sqrt(-1)",
            "log(0)",
            "ln(-5)",
            "1 / 0",
            "5 % 0",
            "pow(2)",
            "sqrt(1, 2)",
            "1e",
            "10^400",
        )
        for (expr in bad) {
            try {
                CalculatorTool.evaluate(expr)
                fail("Expected IllegalArgumentException for: '$expr'")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test fun toolExecuteReturnsFormattedResultAndHandlesErrors() = runTest {
        val tool = CalculatorTool()
        assertEquals("calculate", CalculatorTool.NAME)
        assertEquals("calculate", tool.declaration.name)
        assertTrue(tool.guidanceLine.contains("calculate"))
        val ok = tool.execute(mapOf("expression" to FunctionArgValue.StringValue("3 + 4 * 2")))
        assertEquals(11.0, ok.result["result"] as Double, 1e-9)
        assertEquals("11", ok.result["formatted"])

        val missing = tool.execute(emptyMap())
        assertTrue(missing.result.containsKey("error"))

        val divZero = tool.execute(mapOf("expression" to FunctionArgValue.StringValue("4 / 0")))
        assertTrue(divZero.result["error"].toString().contains("zero", ignoreCase = true))
    }
}
