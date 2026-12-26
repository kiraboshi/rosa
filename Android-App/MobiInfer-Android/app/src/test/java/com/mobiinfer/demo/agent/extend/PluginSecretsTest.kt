package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityRefused
import com.mobiinfer.demo.agent.device.Consent
import com.mobiinfer.demo.agent.device.ConsentStore
import com.mobiinfer.demo.agent.device.FakePreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The secrets a plugin names in its manifest, and the bridge that keeps a request to them. */
class PluginSecretsTest {

    private fun manifest(json: String) = PluginManifests.parse(json)

    private val base = """"name":"asker","version":"1.0","description":"Asks a service.","capabilities":["http"]"""

    @Test
    fun secretsAreReadAsTheStoreKnowsThemAndWrittenOnlyWhenThereAreAny() {
        val secrets = manifest("{$base,\"secrets\":[\"DeepSeek\",\"brave\",\"deepseek\"]}")
        assertEquals(listOf("deepseek", "brave"), secrets.secrets)

        assertEquals("""{$base,"secrets":["deepseek","brave"]}""", PluginManifests.write(secrets))
        assertEquals(secrets, manifest(PluginManifests.write(secrets)))

        // None named: left out, so that a manifest written before secrets existed reads as unchanged.
        val none = manifest("{$base}")
        assertEquals(emptyList<String>(), none.secrets)
        assertEquals("""{$base}""", PluginManifests.write(none))
    }

    @Test
    fun whatIsNotAListOfNamesIsThrownBackWithTheRule() {
        assertEquals(
            "secrets is a list of names of secrets saved in the app's Settings, such as [\"deepseek\", \"brave\"]",
            assertThrows(IllegalArgumentException::class.java) { manifest("{$base,\"secrets\":\"deepseek\"}") }.message,
        )
        assertEquals(
            "A secret's name is 1 to 48 lower-case letters, digits, '.', '_' or '-', starting with a letter or digit; \"my key\" is not",
            assertThrows(IllegalArgumentException::class.java) { manifest("{$base,\"secrets\":[\"my key\"]}") }.message,
        )
    }

    @Test
    fun aPluginWithSecretsNeedsTheHttpCapability() {
        assertEquals(
            "A plugin with secrets needs the \"http\" capability, since a request header is the only place it can use one",
            assertThrows(IllegalArgumentException::class.java) {
                manifest("""{"name":"asker","version":"1.0","description":"Asks.","capabilities":["apps"],"secrets":["deepseek"]}""")
            }.message,
        )
    }

    @Test
    fun aRequestIsMadeForAPluginOnlyWithItsOwnDeclaredSecrets() = runBlocking {
        val screen = Screen()
        val made = ArrayList<Map<String, Any?>>()
        val bridge = PluginDeviceBridge(
            PluginManifest("asker", "1.0", "Asks a service.", setOf(Capability.HTTP), listOf("deepseek")),
            { emptyList() },
            guardWith(screen),
            {},
            root = null,
            http = { request ->
                made += request
                mapOf("status" to 200)
            },
        )

        assertEquals(listOf("deepseek"), bridge.secrets)
        // The user is asked for the capability first, as for any tool.
        assertEquals(
            mapOf("status" to 200),
            bridge.http(mapOf("url" to "https://api.example.com/", "headers" to mapOf("Authorization" to "Bearer \${secret:deepseek}"))),
        )
        assertEquals(listOf(Capability.HTTP), screen.asked)
        assertEquals(1, made.size)

        // A secret it did not name: refused before anything is read, and before the user is asked again.
        val other = assertThrows(CapabilityRefused::class.java) {
            runBlocking { bridge.http(mapOf("url" to "https://api.example.com/", "headers" to mapOf("X-Key" to "\${secret:brave}"))) }
        }
        assertEquals(
            "The plugin \"asker\" did not declare the secret \"brave\", so it may not use it. " +
                "update_plugin can add it to the plugin's secrets; tell the user why it is needed.",
            other.message,
        )
        assertEquals(1, made.size)
        assertEquals(listOf(Capability.HTTP), screen.asked)

        // The capability refused for good: nothing is made, and nobody is asked.
        val denied = ConsentStore(FakePreferences()).also { it.set(Capability.HTTP, Consent.DENY) }
        val asked = PluginDeviceBridge(
            PluginManifest("asker", "1.0", "", setOf(Capability.HTTP), listOf("deepseek")),
            { emptyList() },
            guardWith(Screen(), denied),
            {},
            null,
            http = { error("never") },
        )
        val no = assertThrows(CapabilityRefused::class.java) {
            runBlocking { asked.http(mapOf("url" to "https://api.example.com/", "headers" to mapOf("Authorization" to "\${secret:deepseek}"))) }
        }
        // Said as a refusal for good, which it is: nothing to ask again.
        assertTrue(no.message!!, no.message!!.startsWith("The user did not let the agent use http."))
    }

    @Test
    fun theWayToTheSealingKeyIsKeptFromAPluginWithReflection() {
        // The bridge is hygiene and not a sandbox, but the key that seals secrets gets the same hygiene as the app itself.
        for (keptOut in listOf("java.security.KeyStore", "java.security.Key", "java.security.KeyFactory", "java.security.Security", "android.security.keystore.KeyGenParameterSpec", "android.security.KeyStore")) {
            assertFalse(keptOut, ClassPolicy.allows(keptOut))
        }
        // An ordinary class is still reachable.
        assertTrue(ClassPolicy.allows("java.lang.StringBuilder"))
        assertTrue(ClassPolicy.allows("java.util.ArrayList"))
    }

    @Test
    fun aPluginWithoutTheCapabilityCannotAskForARequestAtAll() {
        val plain = PluginDeviceBridge(PluginManifest("plain", "1.0", "", emptySet()), { emptyList() }, guardWith(Screen()), {}, null, http = { error("never") })

        val refused = assertThrows(CapabilityRefused::class.java) { runBlocking { plain.http(mapOf("url" to "https://api.example.com/")) } }

        assertEquals(
            "The plugin \"plain\" did not declare \"http\", so it may not call mobi.http. update_plugin can give it that capability; tell the user why it is needed.",
            refused.message,
        )
        // A bridge of a build with no way to make requests says that, and only after the user was asked.
        assertEquals(emptyList<String>(), plain.secrets)
        assertThrows(CapabilityRefused::class.java) { runBlocking { RecordingBridge().http(emptyMap()) } }
    }
}
