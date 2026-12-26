package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CalculatorTest {

    private fun formatted(expression: String) = Calculator.evaluateFormatted(expression)

    private fun error(expression: String): String? =
        assertThrows(Calculator.Syntax::class.java) { Calculator.evaluate(expression) }.message

    @Test
    fun precedenceParenthesesAndPowers() {
        assertEquals("7", formatted("1 + 2 * 3"))
        assertEquals("9", formatted("(1 + 2) * 3"))
        // Powers bind from the right and tighter than a leading minus.
        assertEquals("512", formatted("2^3^2"))
        assertEquals("-4", formatted("-2^2"))
        assertEquals("0.125", formatted("2^-3"))
        assertEquals("2", formatted("7 % 5"))
        assertEquals("0.5", formatted("1/2"))
        assertEquals("100002", formatted("1e+5+2"))
        assertEquals("100002", formatted("1e5 + 2"))
        assertEquals("7", formatted("max(1, 2, 3) + min(4, 5)"))
    }

    @Test
    fun functionsConstantsAndImplicitMultiplication() {
        assertEquals(2 * Math.PI, Calculator.evaluate("2pi"), 1e-12)
        assertEquals(15.0, Calculator.evaluate("3(4 + 1)"), 0.0)
        assertEquals(6.0, Calculator.evaluate("(2)(3)"), 0.0)
        assertEquals(Math.sqrt(2.0) * Math.E, Calculator.evaluate("sqrt(2)e"), 1e-12)
        assertEquals(0.5, Calculator.evaluate("sin(pi / 6)"), 1e-12)
        assertEquals(4.0, Calculator.evaluate("log2(16)"), 1e-12)
        assertEquals(3.0, Calculator.evaluate("floor(3.9) + abs(-1) - ceil(.1)"), 1e-12)
    }

    @Test
    fun errorsSayWhatIsWrong() {
        assertEquals("The expression is empty", error("   "))
        assertEquals("The expression ends early", error("2 +"))
        assertEquals("Unexpected '*'", error("2 +* 3"))
        assertEquals("')' expected", error("(1 + 2"))
        assertEquals("')' expected after the arguments of sqrt", error("sqrt(4"))
        assertEquals("Unexpected ')'", error("1 2)"))
        assertEquals("Unexpected ','", error("1, 2"))
        assertEquals("Unexpected character '='", error("2 = 3"))
        assertEquals("'1.2.3' is not a number", error("1.2.3"))
        assertEquals("'.' is not a number", error("."))
        assertEquals("Unknown function 'foo'", error("foo(3)"))
        // A name in front of parentheses is a call, never implicit multiplication.
        assertEquals("Unknown function 'pi'", error("pi(2)"))
        assertEquals("8", formatted("sqrt(16) + pow(2, 2)"))
        assertEquals("Unknown name 'x'", error("2x"))
        assertEquals("sqrt takes one argument", error("sqrt(1, 2)"))
        assertEquals("min takes at least two arguments", error("min(1)"))
        assertEquals("The result is not a finite number", error("1/0"))
        assertEquals("The result is not a finite number", error("0/0"))
        assertEquals("The expression is longer than 500 characters", error("1" + " + 1".repeat(125)))
    }

    @Test
    fun theLengthCapKeepsNestingShallowEnoughToParse() {
        val expression = "(".repeat(249) + "1" + ")".repeat(249)
        assertEquals(1.0, Calculator.evaluate(expression), 0.0)
    }

    @Test
    fun resultsAreFormattedWithoutFloatingPointNoise() {
        assertEquals("0.3", Calculator.format(0.1 + 0.2))
        assertEquals("100", Calculator.format(100.0))
        assertEquals("0", Calculator.format(-0.0))
        assertEquals("-2.5", Calculator.format(-2.5))
        assertEquals("123456789.123", Calculator.format(123456789.123))
        assertEquals("1e+15", Calculator.format(1e15))
        assertEquals("1e-07", Calculator.format(1e-7))
    }
}
