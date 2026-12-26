package com.mobiinfer.demo.agent

import java.util.TimeZone

/**
 * What the tools need from the app: network access that stays inside the
 * address rules, and settings that may change between runs. One instance is
 * built where the agent runtime starts and shared by every run.
 */
internal class AgentToolEnvironment(
    val http: AgentHttp,
    /** Brave Search API key from private preferences; null until the user adds one. */
    val braveApiKey: () -> String? = { null },
    val now: () -> Long = System::currentTimeMillis,
    val timeZone: () -> TimeZone = TimeZone::getDefault,
) {
    companion object {
        fun create(braveApiKey: () -> String?): AgentToolEnvironment =
            AgentToolEnvironment(AgentHttp.create(AddressGuard()), braveApiKey)
    }
}

internal object DefaultTools {
    /** Tools for plain chat: things to look up, nothing that changes the phone. */
    fun chat(environment: AgentToolEnvironment): List<AgentTool> = listOf(
        DateTimeTool.create(environment),
        CalculatorTool.tool,
        WebSearchTool(BraveSearch(environment.http, environment.braveApiKey)).tool,
        PageFetcher(environment.http).tool,
    )

    /** The same tools, with a subagent that can take a long lookup off the main agent's hands. */
    fun withSubagents(
        environment: AgentToolEnvironment,
        llm: AgentLlmClient,
        roles: () -> List<AgentRole>,
        prompt: () -> String? = { null },
    ): List<AgentTool> {
        val base = chat(environment)
        return base + SubagentTool(llm, base, roles(), prompt = prompt).tool
    }
}
