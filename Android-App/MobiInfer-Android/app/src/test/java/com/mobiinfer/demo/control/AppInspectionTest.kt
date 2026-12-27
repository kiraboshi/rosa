package com.mobiinfer.demo.control

import com.mobiinfer.demo.agent.AgentJson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AppInspectionTest {
    private class Fake : ControlWorld {
        var reads = 0
        override fun settings() = mapOf("online" to mapOf("endpoint" to "secret"))
        override fun consents() = mapOf("consents" to emptyList<Any>())
        override suspend fun agentTools() = mapOf("tools" to listOf(mapOf("description" to "secret")))
        override suspend fun agentContext(conversation: String?, trace: String?) = mapOf("systemPrompt" to "secret")
        override suspend fun engine() = mapOf(
            "state" to mapOf("name" to "ready", "message" to "secret"),
            "online" to mapOf("settings" to mapOf("endpoint" to "secret")),
            "memory" to mapOf("availableMb" to (++reads), "unknown" to "secret"),
            "model" to mapOf("id" to "model", "weights" to "secret"),
            "calls" to listOf("secret"))
        override suspend fun decisions() = mapOf("rules" to listOf(mapOf("enabled" to true, "guidance" to "secret")))
        override suspend fun screen() = mapOf("draft" to "secret", "conversation" to "secret", "activity" to "MainActivity")
        override suspend fun servers() = mapOf("local" to mapOf("running" to true, "bindHost" to "secret"))
        override suspend fun models() = mapOf("models" to listOf(mapOf("id" to "id", "installed" to true, "path" to "secret")))
    }

    @Test fun mapIsLazyAndProjectionsOnlyExposeKnownFields() = runBlocking {
        val f = Fake()
        val api = AppInspection(f, f, f, f, f)
        val map = api.inspect(null)["components"] as Map<*, *>
        assertEquals(0, f.reads)
        assertEquals("/v1/engine", map["cache"])
        for (k in map.keys) assertFalse(AgentJson.write(api.inspect(k as String)).contains("secret"))
        assertTrue(api.inspect("screen").toString().contains("MainActivity"))
        assertTrue(api.inspect("rules").toString().contains("enabled=1"))
        assertTrue(api.inspect("services").toString().contains("running=true"))
    }

    @Test fun watchReportsOnlyChangedValuesAndCannotDispatchControlActions() = runBlocking {
        val f = Fake()
        val api = AppInspection(f, f, f, f, f)
        val result = api.inspect("device", 1)
        assertEquals(2, f.reads)
        assertEquals(mapOf("availableMb" to 1), result["previousValues"])
        assertEquals(2, (result["state"] as Map<*, *>)["availableMb"])
        for (bad in listOf("engine/load", "screen/click", "logs", "settings/patch", "questions")) {
            assertEquals(400, (runCatching { api.inspect(bad) }.exceptionOrNull() as Fault).status)
        }
        assertTrue(runCatching { api.inspect("device", 3001) }.isFailure)
        assertEquals(2, f.reads)
    }
}
