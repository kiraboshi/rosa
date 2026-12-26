package com.mobiinfer.demo.agent.extend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The generic bridge on the classes a JVM has; Android's own are reached the same way. */
class ReflectorTest {

    enum class Colour { RED, GREEN }

    /** Stands in for the app, which every reflector hands over as handle 0. */
    class App {
        fun shout(text: String): String = text.uppercase() + "!"
        fun loader(): ClassLoader = javaClass.classLoader!!
        fun name(colour: Colour): String = colour.name.lowercase()
        fun favourite(): Colour = Colour.GREEN
    }

    private val reflector = Reflector(App())

    @Test
    fun enumsGoAcrossByTheirName() {
        assertEquals("red", reflector.callOn(Reflector.ROOT, "name", listOf("RED")))
        assertEquals("red", reflector.callOn(Reflector.ROOT, "name", listOf("red")))
        assertEquals("GREEN", reflector.callOn(Reflector.ROOT, "favourite", emptyList()))
        assertTrue(
            assertThrows(IllegalArgumentException::class.java) { reflector.callOn(Reflector.ROOT, "name", listOf("blue")) }.message!!
                .startsWith("None of App.name takes these arguments"),
        )
    }

    @Test
    fun aClassIsCalledStaticallyWithTheMethodItsArgumentsFit() {
        assertEquals(42L, reflector.callStatic("java.lang.Integer", "parseInt", listOf("42")))
        // By how many arguments there are...
        assertEquals("255", reflector.callStatic("java.lang.Integer", "toString", listOf(255)))
        assertEquals("ff", reflector.callStatic("java.lang.Integer", "toString", listOf(255, 16)))
        // ...and by their kinds: a whole number is an int here and a double there.
        assertEquals(7L, reflector.callStatic("java.lang.Math", "max", listOf(3, 7)))
        assertEquals(7.0, reflector.callStatic("java.lang.Math", "max", listOf(3.5, 7)))
        assertEquals(3L, reflector.callStatic("java.lang.Math", "round", listOf(2.5)))
        assertEquals(7L, reflector.callStatic("java.lang.Integer", "valueOf", listOf("7")))
        assertEquals("true", reflector.callStatic("java.lang.String", "valueOf", listOf(true)))
        assertEquals(listOf(1L, 2L, 3L), reflector.callStatic("java.util.Arrays", "asList", listOf(listOf(1, 2, 3))))
        // A char by a one-letter string.
        assertEquals(true, reflector.callStatic("java.lang.Character", "isDigit", listOf("7")))
    }

    @Test
    fun anObjectIsKeptUnderAHandleAndCalledOnUntilItIsLetGo() {
        val builder = reflector.construct("java.lang.StringBuilder", listOf("a"))
        assertEquals(mapOf("handle" to 1, "class" to "StringBuilder"), builder)

        // Calling on it gives another object, here the builder itself again.
        assertEquals(mapOf("handle" to 2, "class" to "StringBuilder"), reflector.callOn(1, "append", listOf("b")))
        assertEquals("ab", reflector.callOn(1, "toString", emptyList()))
        // Handle 0 is the app itself.
        assertEquals("HI!", reflector.callOn(Reflector.ROOT, "shout", listOf("hi")))
        // A handle goes back in as an argument: {"handle": 1} is the object it names.
        assertEquals("ab", reflector.callStatic("java.lang.String", "valueOf", listOf(mapOf("handle" to 1))))

        assertTrue(reflector.release(1))
        // The app is never let go of.
        assertEquals(false, reflector.release(Reflector.ROOT))
        assertEquals(
            "Handle 1 is no longer valid; make the object again",
            assertThrows(IllegalArgumentException::class.java) { reflector.callOn(1, "toString", emptyList()) }.message,
        )
    }

    @Test
    fun whatIsNotFoundOrDoesNotFitSaysSo() {
        assertEquals("There is no class named \"no.such.Clazz\"", assertThrows(IllegalArgumentException::class.java) {
            reflector.callStatic("no.such.Clazz", "x", emptyList())
        }.message)
        for ((call, expected) in listOf(
            { reflector.callStatic("java.lang.Math", "nope", emptyList()) } to "None of Math.nope takes these arguments: ()",
            { reflector.callStatic("java.lang.Integer", "parseInt", listOf(listOf("a"))) } to "None of Integer.parseInt takes these arguments: (",
            // A method of an object is not a method of its class.
            { reflector.callStatic("java.lang.StringBuilder", "append", listOf("x")) } to "None of StringBuilder.append takes these arguments: (String)",
            { reflector.construct("java.lang.String", listOf(3, 4, 5)) } to "None of String takes these arguments: (Integer, Integer, Integer)",
        )) {
            val message = assertThrows(IllegalArgumentException::class.java) { call() }.message
            assertTrue(message, message!!.startsWith(expected))
        }
        // What the call itself threw comes back as the message.
        assertTrue(
            assertThrows(IllegalArgumentException::class.java) { reflector.callStatic("java.lang.Integer", "parseInt", listOf("nope")) }.message!!
                .startsWith("NumberFormatException"),
        )
    }

    @Test
    fun classesKeptOutOfReachAreRefusedOnTheWayInAndOnTheWayOut() {
        for (name in listOf(
            "java.lang.Runtime", "java.lang.ProcessBuilder", "java.lang.System", "java.lang.ClassLoader", "java.lang.reflect.Method",
            "dalvik.system.PathClassLoader", "com.mobiinfer.demo.agent.AgentTool", "java.lang.Class",
        )) {
            val message = assertThrows(name, IllegalArgumentException::class.java) { reflector.callStatic(name, "toString", emptyList()) }.message
            assertEquals(name, "The bridge does not reach $name. Use mobi.device for what the phone does, or another class.", message)
        }
        // Nor may one of those come back out and be gone on with, under whatever subclass it arrives.
        assertEquals(
            "The bridge does not reach java.lang.ClassLoader. Use mobi.device for what the phone does, or another class.",
            assertThrows(IllegalArgumentException::class.java) { reflector.callOn(Reflector.ROOT, "loader", emptyList()) }.message,
        )
    }

    @Test
    fun plainValuesGoBackAsPlainData() {
        assertEquals(2147483647L, reflector.field(null, "java.lang.Integer", "MAX_VALUE"))
        // An object with public fields shows them, and a handle to go on with.
        val point = reflector.construct("java.awt.Point", listOf(3, 4))
        assertEquals(mapOf("x" to 3L, "y" to 4L, "handle" to 1, "class" to "Point"), point)
        assertEquals(4.0, reflector.callOn(1, "getY", emptyList()))
    }

    @Test
    fun onlySoManyObjectsAreKeptAndTheLeastRecentlyUsedGivesWay() {
        repeat(70) { reflector.construct("java.lang.StringBuilder", listOf("n$it")) }
        // The first one was not touched since; the last was made a moment ago.
        assertThrows(IllegalArgumentException::class.java) { reflector.callOn(1, "toString", emptyList()) }
        assertEquals("n69", reflector.callOn(70, "toString", emptyList()))
    }

    @Test
    fun lettingEverythingGoKeepsTheApp() {
        reflector.construct("java.lang.StringBuilder", listOf("a"))
        reflector.releaseAll()

        assertThrows(IllegalArgumentException::class.java) { reflector.callOn(1, "toString", emptyList()) }
        assertEquals("HI!", reflector.callOn(Reflector.ROOT, "shout", listOf("hi")))
    }
}
