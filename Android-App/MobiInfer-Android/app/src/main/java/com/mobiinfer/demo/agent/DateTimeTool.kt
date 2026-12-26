package com.mobiinfer.demo.agent

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Tells the model what day and time it is. `java.time` is avoided like everywhere else in the app (minSdk 24). */
internal object DateTimeTool {

    fun create(environment: AgentToolEnvironment): AgentTool = create(environment.now, environment.timeZone)

    fun create(now: () -> Long, defaultZone: () -> TimeZone = TimeZone::getDefault): AgentTool = AgentTool(
        name = "get_datetime",
        label = "Get the date and time",
        description = "Returns the current date and time on this device with its time zone, or converted to a named time zone.",
        parameters = """{"type":"object","properties":{"timezone":{"type":"string","description":"An IANA time zone name to convert to, such as \"Asia/Tokyo\" or \"UTC\"; leave it out for this device's zone."}},"additionalProperties":false}""",
    ) {
        val zoneId = args.optionalString("timezone")
        val zone = if (zoneId == null) defaultZone() else zoneNamed(zoneId)
        AgentToolResult.text(format(now(), zone, zoneId != null))
    }

    fun format(instant: Long, zone: TimeZone, converted: Boolean): String {
        val time = Date(instant)
        fun field(pattern: String): String = SimpleDateFormat(pattern, Locale.US).apply { timeZone = zone }.format(time)
        val lines = ArrayList<String>(3)
        lines += (if (converted) "Time there: " else "Local time: ") +
            field("yyyy-MM-dd HH:mm:ss") + ", " + field("EEEE")
        // SimpleDateFormat writes UTC itself as "Z".
        val offset = field("XXX").let { if (it == "Z") "+00:00" else it }
        lines += "Time zone: " + zone.id + " (UTC" + offset + ")"
        if (!converted) lines += "Unix time: $instant"
        return lines.joinToString("\n")
    }

    private fun zoneNamed(id: String): TimeZone {
        if (id !in TimeZone.getAvailableIDs()) {
            throw AgentArgError("Unknown time zone \"$id\". Use an IANA name such as \"Asia/Tokyo\", or \"UTC\".")
        }
        return TimeZone.getTimeZone(id)
    }
}

/** Exact arithmetic, so the model does not have to estimate. */
internal object CalculatorTool {
    val tool = AgentTool(
        name = "calculator",
        label = "Calculate",
        description = "Evaluates a mathematical expression: + - * / % ^, parentheses, functions such as sqrt, sin, cos, log, exp, round, min, max, pow, and the constants pi and e. Use it for arithmetic instead of estimating.",
        parameters = """{"type":"object","required":["expression"],"properties":{"expression":{"type":"string","description":"The expression, for example \"(1234 * 5678) / (3.2 + 1)\" or \"sqrt(2^10)\"."}},"additionalProperties":false}""",
    ) {
        AgentToolResult.text(Calculator.evaluateFormatted(args.string("expression")))
    }
}
