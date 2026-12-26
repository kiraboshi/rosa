package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentArgsTest {

    private val args = AgentArgs(
        AgentJson.parseArguments(
            """{"name":"kira","n":3,"big":9007199254740993,"ratio":0.5,"whole":2.0,"on":true,"tags":["a","b"],"nil":null}""",
        ),
    )

    @Test
    fun numbersReadBackAsLongOrDoubleAndConvertOnDemand() {
        assertEquals(3, args.int("n"))
        assertEquals(3L, args.long("n"))
        assertEquals(3.0, args.double("n"), 0.0)
        assertEquals(9007199254740993L, args.long("big"))
        assertEquals(0.5, args.double("ratio"), 0.0)
        // JSON "2.0" is the integer 2.
        assertEquals(2, args.int("whole"))
        assertEquals(2L, args.long("whole"))
    }

    @Test
    fun scalarsListsAndOptionals() {
        assertEquals("kira", args.string("name"))
        assertTrue(args.boolean("on"))
        assertEquals(listOf("a", "b"), args.stringList("tags"))
        assertNull(args.optionalString("nil"))
        assertNull(args.optionalInt("nil"))
        assertNull(args.optionalBoolean("nil"))
        assertEquals("3", AgentArgs(mapOf("n" to 3L)).string("n"))
        assertTrue(args.contains("nil"))
    }

    @Test
    fun wrongTypesFailWithAMessageNamingTheArgument() {
        assertEquals("Argument \"name\" must be an integer", assertThrows(AgentArgError::class.java) { args.int("name") }.message)
        assertEquals("Argument \"ratio\" must be an integer", assertThrows(AgentArgError::class.java) { args.int("ratio") }.message)
        assertEquals("Argument \"on\" must be a number", assertThrows(AgentArgError::class.java) { args.double("on") }.message)
        assertEquals("Argument \"name\" must be true or false", assertThrows(AgentArgError::class.java) { args.boolean("name") }.message)
        assertEquals("Argument \"tags\" must be a string", assertThrows(AgentArgError::class.java) { args.string("tags") }.message)
        assertEquals("Argument \"n\" must be a list of strings", assertThrows(AgentArgError::class.java) { args.stringList("n") }.message)
        assertEquals("Argument \"nil\" must be a string", assertThrows(AgentArgError::class.java) { args.string("nil") }.message)
        assertEquals(
            "Argument \"big\" is out of integer range",
            assertThrows(AgentArgError::class.java) { args.int("big") }.message,
        )
    }

    @Test
    fun jsonWritesMapsAndListsDeterministicallyAndRoundTrips() {
        val value = linkedMapOf(
            "b" to listOf(1L, 2.5, true, null),
            "a" to "quote \" and \n newline and 中文",
            "nested" to mapOf("k" to emptyList<Any>()),
        )
        val written = AgentJson.write(value)
        assertEquals(
            """{"b":[1,2.5,true,null],"a":"quote \" and \n newline and 中文","nested":{"k":[]}}""",
            written,
        )
        assertEquals(value, AgentJson.parseObject(written))
    }

    @Test
    fun parseObjectRejectsEverythingButAnObject() {
        assertThrows(IllegalArgumentException::class.java) { AgentJson.parseObject("[]") }
        assertThrows(IllegalArgumentException::class.java) { AgentJson.parseObject("null") }
        assertThrows(IllegalArgumentException::class.java) { AgentJson.parseObject("") }
        assertThrows(IllegalArgumentException::class.java) { AgentJson.write(mapOf("x" to Double.NaN)) }
    }

    @Test
    fun userMessagesCarryTextAndImages() {
        val image = ContentBlock.Image("AAAA", "image/jpeg")
        val message = userMessage("what is this?", listOf(image))
        assertEquals("what is this?", message.text)
        assertEquals(listOf<ContentBlock>(ContentBlock.Text("what is this?"), image), message.content)
        // An image-only turn has no empty text part.
        assertEquals(listOf<ContentBlock>(image), userMessage("", listOf(image)).content)
    }
}
