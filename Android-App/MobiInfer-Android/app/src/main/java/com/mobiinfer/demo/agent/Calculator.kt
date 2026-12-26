package com.mobiinfer.demo.agent

/**
 * Arithmetic for the calculator tool: `+ - * / % ^`, parentheses, unary
 * minus, implicit multiplication (`2pi`, `3(4+1)`), the usual functions and
 * the constants `pi` and `e`. A small recursive-descent parser rather than a
 * scripting engine, so nothing a model writes can execute.
 */
object Calculator {

    /** Thrown with a message that tells the model what was wrong. */
    class Syntax(message: String) : IllegalArgumentException(message)

    private const val MAX_LENGTH = 500

    fun evaluate(expression: String): Double {
        if (expression.isBlank()) throw Syntax("The expression is empty")
        if (expression.length > MAX_LENGTH) throw Syntax("The expression is longer than $MAX_LENGTH characters")
        val value = Parser(tokenize(expression)).parse()
        if (!value.isFinite()) throw Syntax("The result is not a finite number")
        return value
    }

    fun evaluateFormatted(expression: String): String = format(evaluate(expression))

    /** Whole numbers without a fraction, otherwise up to 12 significant digits. */
    fun format(value: Double): String {
        if (value == Math.rint(value) && Math.abs(value) < 1e15) return value.toLong().toString()
        // Java's %g keeps trailing zeros ("1.00000000000e+15"); the model reads "1e+15" better.
        val text = "%.12g".format(java.util.Locale.ROOT, value)
        val exponentAt = text.indexOf('e')
        val mantissa = if (exponentAt >= 0) text.substring(0, exponentAt) else text
        val trimmed = if ('.' in mantissa) mantissa.trimEnd('0').trimEnd('.') else mantissa
        return trimmed + (if (exponentAt >= 0) text.substring(exponentAt) else "")
    }

    private enum class Kind { NUMBER, IDENT, SYMBOL }

    private class Token(val kind: Kind, val text: String, val number: Double = 0.0)

    private fun tokenize(input: String): List<Token> {
        val tokens = ArrayList<Token>()
        var index = 0

        // A number, name or '(' directly after a value means multiplication.
        fun implicitTimes() {
            val last = tokens.lastOrNull()
            if (last != null && (last.kind != Kind.SYMBOL || last.text == ")")) {
                tokens += Token(Kind.SYMBOL, "*")
            }
        }

        while (index < input.length) {
            val ch = input[index]
            when {
                ch.isWhitespace() -> index++
                ch == '(' -> {
                    // After a name this is a function call; after anything else, multiplication.
                    if (tokens.lastOrNull()?.kind != Kind.IDENT) implicitTimes()
                    tokens += Token(Kind.SYMBOL, "(")
                    index++
                }
                ch in "+-*/%^()," -> {
                    tokens += Token(Kind.SYMBOL, ch.toString())
                    index++
                }
                ch.isAsciiDigit() || ch == '.' -> {
                    implicitTimes()
                    val start = index
                    while (index < input.length && (input[index].isAsciiDigit() || input[index] == '.')) index++
                    // An exponent only counts when it is complete (e3, e+3, e-3).
                    if (index < input.length && (input[index] == 'e' || input[index] == 'E')) {
                        var end = index + 1
                        if (end < input.length && (input[end] == '+' || input[end] == '-')) end++
                        if (end < input.length && input[end].isAsciiDigit()) {
                            end++
                            while (end < input.length && input[end].isAsciiDigit()) end++
                            index = end
                        }
                    }
                    val text = input.substring(start, index)
                    val number = text.toDoubleOrNull()
                    if (number == null || !number.isFinite()) throw Syntax("'$text' is not a number")
                    tokens += Token(Kind.NUMBER, text, number)
                }
                ch.isAsciiLetterOrUnderscore() -> {
                    implicitTimes()
                    val start = index
                    while (index < input.length &&
                        (input[index].isAsciiLetterOrUnderscore() || input[index].isAsciiDigit())
                    ) index++
                    tokens += Token(Kind.IDENT, input.substring(start, index))
                }
                else -> throw Syntax("Unexpected character '$ch'")
            }
        }
        return tokens
    }

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

    private fun Char.isAsciiLetterOrUnderscore(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this == '_'

    private class Parser(private val tokens: List<Token>) {
        private var position = 0

        /** The whole input must be one expression; a stray `)` or `,` is an error. */
        fun parse(): Double {
            val value = parseExpression()
            nextOrNull()?.let { throw Syntax("Unexpected '${it.text}'") }
            return value
        }

        private fun parseExpression(): Double {
            var value = parseTerm()
            while (true) {
                when (peek()) {
                    "+" -> { advance(); value += parseTerm() }
                    "-" -> { advance(); value -= parseTerm() }
                    // Anything else ends the expression for the enclosing group or argument list.
                    else -> return value
                }
            }
        }

        private fun parseTerm(): Double {
            var value = parseUnary()
            while (true) {
                when (peek()) {
                    "*" -> { advance(); value *= parseUnary() }
                    "/" -> { advance(); value /= parseUnary() }
                    "%" -> { advance(); value %= parseUnary() }
                    else -> return value
                }
            }
        }

        private fun parseUnary(): Double {
            when (peek()) {
                "-" -> { advance(); return -parseUnary() }
                "+" -> { advance(); return parseUnary() }
            }
            return parsePower()
        }

        /** Right-associative, so `2^3^2` is 512. */
        private fun parsePower(): Double {
            val base = parseAtom()
            if (peek() == "^") {
                advance()
                return Math.pow(base, parseUnary())
            }
            return base
        }

        private fun parseAtom(): Double {
            val token = nextOrNull() ?: throw Syntax("The expression ends early")
            return when (token.kind) {
                Kind.NUMBER -> token.number
                Kind.SYMBOL -> if (token.text == "(") {
                    val value = parseExpression()
                    if (peek() != ")") throw Syntax("')' expected")
                    advance()
                    value
                } else {
                    throw Syntax("Unexpected '${token.text}'")
                }
                Kind.IDENT -> {
                    val name = token.text.lowercase(java.util.Locale.ROOT)
                    if (peek() == "(") {
                        advance()
                        val arguments = ArrayList<Double>(2)
                        while (true) {
                            arguments += parseExpression()
                            if (peek() != ",") break
                            advance()
                        }
                        if (peek() != ")") throw Syntax("')' expected after the arguments of $name")
                        advance()
                        call(name, arguments)
                    } else {
                        when (name) {
                            "pi" -> Math.PI
                            "e" -> Math.E
                            else -> throw Syntax("Unknown name '${token.text}'")
                        }
                    }
                }
            }
        }

        private fun call(name: String, arguments: List<Double>): Double {
            fun one(): Double =
                if (arguments.size == 1) arguments[0] else throw Syntax("$name takes one argument")

            return when (name) {
                "sqrt" -> Math.sqrt(one())
                "cbrt" -> Math.cbrt(one())
                "abs" -> Math.abs(one())
                "ln" -> Math.log(one())
                "log" -> Math.log10(one())
                "log2" -> Math.log(one()) / Math.log(2.0)
                "exp" -> Math.exp(one())
                "sin" -> Math.sin(one())
                "cos" -> Math.cos(one())
                "tan" -> Math.tan(one())
                "asin" -> Math.asin(one())
                "acos" -> Math.acos(one())
                "atan" -> Math.atan(one())
                "sinh" -> Math.sinh(one())
                "cosh" -> Math.cosh(one())
                "tanh" -> Math.tanh(one())
                "floor" -> Math.floor(one())
                "ceil" -> Math.ceil(one())
                "round" -> Math.round(one()).toDouble()
                "min" -> if (arguments.size >= 2) arguments.min() else throw Syntax("min takes at least two arguments")
                "max" -> if (arguments.size >= 2) arguments.max() else throw Syntax("max takes at least two arguments")
                "pow" -> if (arguments.size == 2) Math.pow(arguments[0], arguments[1]) else throw Syntax("pow takes two arguments")
                else -> throw Syntax("Unknown function '$name'")
            }
        }

        private fun peek(): String? = tokens.getOrNull(position)?.text

        private fun advance() {
            position++
        }

        private fun nextOrNull(): Token? = tokens.getOrNull(position)?.also { position++ }
    }
}
