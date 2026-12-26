package com.mobiinfer.demo.agent.device

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityGuardTest {

    /** Plays the user: answers in order and remembers which Android permissions exist. */
    private class Screen(vararg answers: AccessPrompter.Answer?) : AccessPrompter {
        private val next = ArrayDeque(answers.toList())
        val asked = ArrayList<Capability>()
        val requested = ArrayList<Capability>()
        val confirmed = ArrayList<String>()
        var answerToConfirm = true
        val grants = HashSet<Capability>()

        override suspend fun ask(capability: Capability): AccessPrompter.Answer? {
            asked += capability
            return next.removeFirstOrNull()
        }

        override suspend fun requestPermissions(capability: Capability): Boolean {
            requested += capability
            return if (capability in grantedOnRequest) {
                grants += capability
                true
            } else {
                false
            }
        }

        override suspend fun confirm(title: String, lines: List<Pair<String, String>>): Boolean {
            confirmed += title
            return answerToConfirm
        }

        override suspend fun askQuestion(question: String, options: List<String>): String? = null

        /** Capabilities whose Android dialog ends in a grant. */
        var grantedOnRequest: Set<Capability> = emptySet()
    }

    private val prefs = FakePreferences()
    private val consent = ConsentStore(prefs)
    private lateinit var screen: Screen
    private val granted = HashSet<Capability>()

    private fun guard(vararg answers: AccessPrompter.Answer?): CapabilityGuard {
        screen = Screen(*answers)
        return CapabilityGuard(consent, { capability -> capability.permissions.all { capability in granted } }, screen)
    }

    @Test
    fun decisionsAreKeptBetweenRuns() {
        assertEquals(Consent.ASK, consent.choice(Capability.CONTACTS))
        consent.set(Capability.CONTACTS, Consent.ALLOW)
        assertEquals(Consent.ALLOW, ConsentStore(prefs).choice(Capability.CONTACTS))
        assertEquals(Consent.ASK, consent.choice(Capability.CAMERA))
        consent.clear()
        assertEquals(Consent.ASK, consent.choice(Capability.CONTACTS))
    }

    @Test
    fun whatAsksNothingIsNeverStopped() = runBlocking {
        val guard = guard()

        guard.require(Capability.FEEDBACK)

        assertTrue(screen.asked.isEmpty())
        assertEquals(Consent.ASK, consent.choice(Capability.FEEDBACK))
    }

    @Test
    fun withNoScreenToAskOnOnlyWhatWasAllowedForGoodGoesThrough() = runBlocking {
        granted += Capability.CLIPBOARD
        val guard = CapabilityGuard(consent, { capability -> capability in granted }, basePrompter = null)

        // Never allowed: refused, and the model is told not to push.
        val refused = assertThrows(CapabilityRefused::class.java) { runBlocking { guard.require(Capability.CLIPBOARD) } }
        assertEquals(
            "The user did not let the agent use clipboard. Do not try again on your own; ask the user if it matters.",
            refused.message,
        )
        // Android has not granted it: refused even once allowed.
        consent.set(Capability.LOCATION, Consent.ALLOW)
        assertThrows(CapabilityRefused::class.java) { runBlocking { guard.require(Capability.LOCATION) } }
        // Allowed for good and granted: fine with nobody to ask.
        consent.set(Capability.CLIPBOARD, Consent.ALLOW)
        guard.require(Capability.CLIPBOARD)
    }

    @Test
    fun theFirstUseAsksAndAPermissionForGoodIsRemembered() = runBlocking {
        granted += Capability.CLIPBOARD
        val guard = guard(AccessPrompter.Answer.ALWAYS)

        assertTrue(guard.admit(Capability.CLIPBOARD))
        assertEquals(listOf(Capability.CLIPBOARD), screen.asked)
        assertEquals(Consent.ALLOW, consent.choice(Capability.CLIPBOARD))

        // Not asked again, ever.
        assertTrue(guard.admit(Capability.CLIPBOARD))
        assertEquals(1, screen.asked.size)
        assertTrue(CapabilityGuard(consent, { true }, null).admit(Capability.CLIPBOARD))
    }

    @Test
    fun allowedOnceMeansAskedAgainNextTime() = runBlocking {
        granted += Capability.CLIPBOARD
        val guard = guard(AccessPrompter.Answer.ONCE, AccessPrompter.Answer.ONCE)

        assertTrue(guard.admit(Capability.CLIPBOARD))
        assertTrue(guard.admit(Capability.CLIPBOARD))

        assertEquals(2, screen.asked.size)
        assertEquals(Consent.ASK, consent.choice(Capability.CLIPBOARD))
    }

    @Test
    fun aNoIsRememberedAndNothingIsAskedAgain() = runBlocking {
        granted += Capability.CLIPBOARD
        val guard = guard(AccessPrompter.Answer.NO)

        assertFalse(guard.admit(Capability.CLIPBOARD))
        assertFalse(guard.admit(Capability.CLIPBOARD))

        assertEquals(1, screen.asked.size)
        assertEquals(Consent.DENY, consent.choice(Capability.CLIPBOARD))
    }

    @Test
    fun androidsOwnDialogFollowsTheUsersYes() = runBlocking {
        val screen = Screen(AccessPrompter.Answer.ONCE).apply { grantedOnRequest = setOf(Capability.LOCATION) }
        val guard = CapabilityGuard(consent, { capability -> capability in screen.grants }, screen)

        assertTrue(guard.admit(Capability.LOCATION))

        assertEquals(listOf(Capability.LOCATION), screen.asked)
        assertEquals(listOf(Capability.LOCATION), screen.requested)
    }

    @Test
    fun whenAndroidSaysNoTheCapabilityStaysClosed() = runBlocking {
        val screen = Screen(AccessPrompter.Answer.ALWAYS)
        val guard = CapabilityGuard(consent, { false }, screen)

        assertFalse(guard.admit(Capability.CONTACTS))

        assertEquals(listOf(Capability.CONTACTS), screen.requested)
        // The user said always, so Android is asked again next time rather than the user.
        assertEquals(Consent.ALLOW, consent.choice(Capability.CONTACTS))
    }

    @Test
    fun aScreenThatGoesAwayMidQuestionRefuses() = runBlocking {
        granted += Capability.CLIPBOARD
        val guard = guard(null)

        assertFalse(guard.admit(Capability.CLIPBOARD))
        assertEquals(Consent.ASK, consent.choice(Capability.CLIPBOARD))
    }

    @Test
    fun whatReachesOthersIsConfirmedEveryTime() = runBlocking {
        granted += Capability.MESSAGES
        val guard = guard(AccessPrompter.Answer.ALWAYS, AccessPrompter.Answer.ALWAYS)

        assertTrue(guard.admit(Capability.MESSAGES))
        assertTrue(guard.admit(Capability.MESSAGES))

        assertEquals(2, screen.asked.size)
        assertEquals(Consent.ASK, consent.choice(Capability.MESSAGES))
    }

    @Test
    fun theSurfaceAttachedLastIsAskedAndTheOneBeforeItTakesOverWhenItLeaves() = runBlocking {
        granted += Capability.CLIPBOARD
        val bubble = Screen(AccessPrompter.Answer.ONCE)
        val chat = Screen(AccessPrompter.Answer.ALWAYS)
        val guard = CapabilityGuard(consent, { capability -> capability in granted }, null)

        // Nobody is in front: only what was allowed for good goes through.
        assertFalse(guard.admit(Capability.CLIPBOARD))

        // The bubble is up, then the chat comes in front of it: the chat is asked.
        guard.attach("bubble", bubble)
        guard.attach("chat", chat)
        assertTrue(guard.admit(Capability.CLIPBOARD))
        assertEquals(listOf(Capability.CLIPBOARD), chat.asked)
        assertTrue(bubble.asked.isEmpty())

        // The chat goes away: the bubble is asked again. Re-attaching the same
        // owner first does not stack a second copy of it.
        consent.set(Capability.CLIPBOARD, Consent.ASK)
        guard.attach("chat", chat)
        guard.detach("chat")
        assertTrue(guard.admit(Capability.CLIPBOARD))
        assertEquals(listOf(Capability.CLIPBOARD), bubble.asked)
        assertEquals(1, chat.asked.size)

        // The last surface goes away too: nothing can be asked any more.
        consent.set(Capability.CLIPBOARD, Consent.ASK)
        guard.detach("bubble")
        assertFalse(guard.admit(Capability.CLIPBOARD))
    }

    @Test
    fun whenEveryAttachedSurfaceIsGoneTheAppWideOneIsAskedAgain() = runBlocking {
        val alwaysThere = Screen(AccessPrompter.Answer.ONCE)
        val bubble = Screen(AccessPrompter.Answer.NO)
        val guard = CapabilityGuard(consent, { true }, alwaysThere)

        guard.attach("bubble", bubble)
        assertFalse(guard.admit(Capability.CLIPBOARD))
        assertTrue(alwaysThere.asked.isEmpty())

        consent.set(Capability.CLIPBOARD, Consent.ASK)
        guard.detach("bubble")
        assertTrue(guard.admit(Capability.CLIPBOARD))
        assertEquals(listOf(Capability.CLIPBOARD), alwaysThere.asked)
    }

    @Test
    fun everyCapabilityIsClassified() {
        assertEquals(Risk.NONE, Capability.FEEDBACK.risk)
        assertTrue(Capability.entries.none { it.risk == Risk.NONE && it.permissions.isNotEmpty() })
        // Reaching other people and the shell are never allowed for good: every use is confirmed.
        assertEquals(listOf(Capability.MESSAGES, Capability.SHELL), Capability.entries.filter { it.risk == Risk.CRITICAL })
        // Only adb can grant these; Android is never asked.
        assertEquals(listOf(Capability.SETTINGS, Capability.LOGS), Capability.entries.filter { it.grant == Grant.ADB })
        assertEquals(listOf("android.permission.SEND_SMS"), Capability.MESSAGES.permissions)
        // Reading what the phone kept is personal data, asked for until allowed for good; the listener asks Android for nothing.
        assertEquals(listOf("android.permission.READ_SMS"), Capability.SMS.permissions)
        assertEquals(listOf("android.permission.READ_CALL_LOG"), Capability.CALL_LOG.permissions)
        for (reading in listOf(Capability.SMS, Capability.CALL_LOG, Capability.NOTIFICATIONS)) {
            assertEquals(reading.name, Risk.HIGH, reading.risk)
        }
        assertEquals(Grant.RUNTIME, Capability.SMS.grant)
        assertEquals(Grant.RUNTIME, Capability.CALL_LOG.grant)
        assertTrue(Capability.NOTIFICATIONS.permissions.isEmpty())
        assertEquals(Grant.NONE, Capability.NOTIFICATIONS.grant)
        assertEquals(2, Capability.CALENDAR.permissions.size)
    }

    @Test
    fun aCapabilityOnlyAdbCanGrantIsNeverAskedOfAndroid() = runBlocking {
        val screen = Screen(AccessPrompter.Answer.ALWAYS)
        val guard = CapabilityGuard(consent, { false }, screen)

        assertFalse(guard.admit(Capability.SETTINGS))

        // No dialog that Android would only refuse; the model is told where the grant comes from.
        assertTrue(screen.requested.isEmpty())
        val refused = assertThrows(CapabilityRefused::class.java) { runBlocking { guard.require(Capability.SETTINGS) } }
        assertEquals(
            "The agent may not use settings yet: it needs a one-time grant that only adb can give. " +
                "request_access opens the app's Permissions & access screen, which shows the command; the grant is the user's to give.",
            refused.message,
        )
    }

    @Test
    fun aYesToExactlyWhatWillHappenCoversTheGeneralQuestion() = runBlocking {
        val screen = Screen().apply { grantedOnRequest = setOf(Capability.MESSAGES) }
        val guard = CapabilityGuard(consent, { capability -> capability in screen.grants }, screen)

        // Nothing was decided about messages; their content was confirmed, and that is enough.
        assertTrue(guard.admitConfirmed(Capability.MESSAGES))
        assertTrue(screen.asked.isEmpty())
        assertEquals(listOf(Capability.MESSAGES), screen.requested)

        // A "never" from before still stands.
        consent.set(Capability.MESSAGES, Consent.DENY)
        assertFalse(guard.admitConfirmed(Capability.MESSAGES))
        assertEquals(1, screen.requested.size)
    }

    @Test
    fun withNobodyToShowItToNothingIsConfirmed() = runBlocking {
        val guard = CapabilityGuard(consent, { true }, null)

        assertFalse(guard.confirm("Send this?", listOf("To" to "123")))
        assertFalse(guard.canAsk)
    }

    @Test
    fun aChangeToItselfIsShownWithItsSourceAndWithNobodyItIsNot() = runBlocking {
        val guard = guard()
        assertEquals(Consent.ASK, guard.decision(Capability.PLUGINS))
        // Shown like an exact confirmation, so a screen that has no dialog of its own for it still shows it.
        screen.answerToConfirm = true
        assertTrue(guard.approve("Install plugin \"x\"?", listOf("Source" to "10 characters"), "let x = 1;"))
        assertEquals(listOf("Install plugin \"x\"?"), screen.confirmed)
        assertTrue(screen.asked.isEmpty())

        // The decision behind it can be read from the same place as any other.
        consent.set(Capability.PLUGINS, Consent.DENY)
        assertEquals(Consent.DENY, guard.decision(Capability.PLUGINS))

        // With nobody attached, there is nobody to show it to.
        assertFalse(CapabilityGuard(consent, { true }, basePrompter = null).approve("Install?", emptyList(), "x"))
        assertTrue(guard.canAsk)
    }
}
