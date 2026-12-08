package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Safe pure-Kotlin mathematical expression evaluator exposed as a tool. */
class CalculatorTool : NanoTool {

    override val declaration = FunctionDeclaration(
        NAME,
        "Evaluate a mathematical expression using +, -, *, /, ^, %, parentheses, constants (pi, e), and math functions (sqrt, abs, sin, cos, tan, log, ln, round, floor, ceil, min, max, pow).",
        FunctionSchema(
            FunctionType.OBJECT,
            null,
            mapOf(
                "expression" to FunctionSchema(
                    FunctionType.STRING,
                    "The mathematical expression to evaluate, e.g. '(12.5 * 4) + sqrt(81)'",
                ),
            ),
            listOf("expression"),
        ),
    )

    override val guidanceLine: String =
        "Call $NAME for arithmetic, percentages, powers, roots, logarithms, or trigonometry instead of computing in your head."

    override fun activityLabel(args: Map<String, FunctionArgValue>): String {
        val expr = args.stringArg("expression")?.trim().orEmpty()
        return if (expr.isNotEmpty()) "Calculating ${expr.take(40)}" else "Calculating"
    }

    override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
        val expression = args.stringArg("expression")?.trim()
        if (expression.isNullOrEmpty()) {
            return ToolOutput(mapOf("error" to "Missing required parameter 'expression'."))
        }
        return try {
            val value = evaluate(expression)
            ToolOutput(
                mapOf(
                    "expression" to expression,
                    "result" to value,
                    "formatted" to formatNumber(value),
                ),
            )
        } catch (e: IllegalArgumentException) {
            ToolOutput(
                mapOf(
                    "error" to (e.message ?: "Invalid mathematical expression."),
                    "expression" to expression,
                ),
            )
        }
    }

    /** Evaluates [expression] safely using a recursive-descent parser. */
    fun evaluate(expression: String): Double = Companion.evaluate(expression)

    private class Parser(private val input: String) {
        private var pos = 0
        private var depth = 0

        fun parse(): Double {
            val value = parseExpression()
            skipWhitespace()
            if (pos < input.length) {
                throw IllegalArgumentException("Unexpected character '${input[pos]}' at position $pos")
            }
            return normalizeResult(value)
        }

        private fun parseExpression(): Double {
            var left = parseTerm()
            while (true) {
                skipWhitespace()
                left = when {
                    match('+') -> requireFinite(left + parseTerm())
                    match('-') -> requireFinite(left - parseTerm())
                    else -> return left
                }
            }
        }

        private fun parseTerm(): Double {
            var left = parseUnary()
            while (true) {
                skipWhitespace()
                left = when {
                    match('*') -> requireFinite(left * parseUnary())
                    match('/') -> {
                        val right = parseUnary()
                        if (right == 0.0) throw IllegalArgumentException("Division by zero")
                        requireFinite(left / right)
                    }
                    match('%') -> {
                        val right = parseUnary()
                        if (right == 0.0) throw IllegalArgumentException("Division by zero")
                        requireFinite(left % right)
                    }
                    else -> return left
                }
            }
        }

        private fun parseUnary(): Double {
            skipWhitespace()
            return when {
                match('+') -> parseUnary()
                match('-') -> normalizeResult(-parseUnary())
                else -> parsePower()
            }
        }

        private fun parsePower(): Double {
            val base = parsePrimary()
            skipWhitespace()
            if (!match('^')) return base
            val exponent = parseUnary()
            return requireFinite(base.pow(exponent))
        }

        private fun parsePrimary(): Double {
            skipWhitespace()
            if (pos >= input.length) {
                throw IllegalArgumentException("Unexpected end of expression")
            }
            val ch = input[pos]
            if (ch == '(') {
                if (++depth > MAX_DEPTH) {
                    throw IllegalArgumentException("Expression nesting is too deep")
                }
                pos++
                val value = parseExpression()
                skipWhitespace()
                if (!match(')')) {
                    throw IllegalArgumentException("Missing closing parenthesis ')'")
                }
                depth--
                return value
            }
            if (ch.isDigit() || ch == '.') {
                return parseNumber()
            }
            if (ch.isLetter() || ch == '_') {
                return parseIdentifierOrCall()
            }
            throw IllegalArgumentException("Unexpected character '$ch' at position $pos")
        }

        private fun parseNumber(): Double {
            val start = pos
            var hasDigits = false
            while (pos < input.length && input[pos].isDigit()) {
                hasDigits = true
                pos++
            }
            if (pos < input.length && input[pos] == '.') {
                pos++
                while (pos < input.length && input[pos].isDigit()) {
                    hasDigits = true
                    pos++
                }
            }
            if (!hasDigits) {
                throw IllegalArgumentException("Invalid number at position $start")
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) {
                    pos++
                }
                val expStart = pos
                while (pos < input.length && input[pos].isDigit()) {
                    pos++
                }
                if (pos == expStart) {
                    throw IllegalArgumentException("Invalid exponent in number at position $start")
                }
            }
            val raw = input.substring(start, pos)
            val parsed = raw.toDoubleOrNull()
                ?: throw IllegalArgumentException("Invalid number '$raw'")
            return requireFinite(parsed)
        }

        private fun parseIdentifierOrCall(): Double {
            val start = pos
            while (pos < input.length && (input[pos].isLetterOrDigit() || input[pos] == '_')) {
                pos++
            }
            val name = input.substring(start, pos).lowercase(Locale.ROOT)
            skipWhitespace()
            if (!match('(')) {
                return when (name) {
                    "pi" -> Math.PI
                    "e" -> Math.E
                    else -> throw IllegalArgumentException("Unknown identifier '$name'")
                }
            }
            if (++depth > MAX_DEPTH) {
                throw IllegalArgumentException("Expression nesting is too deep")
            }
            val args = mutableListOf<Double>()
            skipWhitespace()
            if (!match(')')) {
                while (true) {
                    args += parseExpression()
                    skipWhitespace()
                    if (match(')')) break
                    if (!match(',')) {
                        throw IllegalArgumentException("Expected ',' or ')' in call to '$name'")
                    }
                }
            }
            depth--
            return evalFunction(name, args)
        }

        private fun evalFunction(name: String, args: List<Double>): Double =
            when (name) {
                "sqrt" -> {
                    requireArity(name, args, 1)
                    if (args[0] < 0.0) throw IllegalArgumentException("Square root of negative number")
                    requireFinite(sqrt(args[0]))
                }
                "abs" -> {
                    requireArity(name, args, 1)
                    requireFinite(abs(args[0]))
                }
                "sin" -> {
                    requireArity(name, args, 1)
                    requireFinite(sin(args[0]))
                }
                "cos" -> {
                    requireArity(name, args, 1)
                    requireFinite(cos(args[0]))
                }
                "tan" -> {
                    requireArity(name, args, 1)
                    requireFinite(tan(args[0]))
                }
                "log" -> {
                    requireArity(name, args, 1)
                    if (args[0] <= 0.0) throw IllegalArgumentException("Logarithm argument must be positive")
                    requireFinite(log10(args[0]))
                }
                "ln" -> {
                    requireArity(name, args, 1)
                    if (args[0] <= 0.0) throw IllegalArgumentException("Logarithm argument must be positive")
                    requireFinite(ln(args[0]))
                }
                "round" -> {
                    requireArity(name, args, 1)
                    requireFinite(round(args[0]))
                }
                "floor" -> {
                    requireArity(name, args, 1)
                    requireFinite(floor(args[0]))
                }
                "ceil" -> {
                    requireArity(name, args, 1)
                    requireFinite(ceil(args[0]))
                }
                "min" -> {
                    if (args.isEmpty()) throw IllegalArgumentException("Function 'min' requires at least 1 argument")
                    requireFinite(args.min())
                }
                "max" -> {
                    if (args.isEmpty()) throw IllegalArgumentException("Function 'max' requires at least 1 argument")
                    requireFinite(args.max())
                }
                "pow" -> {
                    requireArity(name, args, 2)
                    requireFinite(args[0].pow(args[1]))
                }
                else -> throw IllegalArgumentException("Unknown function '$name'")
            }

        private fun requireArity(name: String, args: List<Double>, expected: Int) {
            if (args.size != expected) {
                throw IllegalArgumentException("Function '$name' expects $expected argument(s), got ${args.size}")
            }
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) pos++
        }

        private fun match(expected: Char): Boolean {
            if (pos < input.length && input[pos] == expected) {
                pos++
                return true
            }
            return false
        }
    }

    companion object {
        const val NAME = "calculate"
        private const val MAX_LENGTH = 500
        private const val MAX_DEPTH = 64

        /** Evaluates [expression] safely using a pure-Kotlin recursive-descent parser. */
        fun evaluate(expression: String): Double {
            val trimmed = expression.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("Expression cannot be empty")
            if (trimmed.length > MAX_LENGTH) throw IllegalArgumentException("Expression is too long")
            return Parser(trimmed).parse()
        }

        private fun requireFinite(value: Double): Double {
            if (!value.isFinite()) {
                throw IllegalArgumentException("Result is undefined or out of range")
            }
            return normalizeResult(value)
        }

        private fun normalizeResult(value: Double): Double = if (value == 0.0) 0.0 else value

        private fun formatNumber(value: Double): String {
            val normalized = normalizeResult(value)
            if (normalized % 1.0 == 0.0 && abs(normalized) <= 1e15) {
                return normalized.toLong().toString()
            }
            return normalized.toString()
        }
    }
}
