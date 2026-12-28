package com.airbnb.skipper.admin

import org.graalvm.polyglot.Context
import org.graalvm.polyglot.Value
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** Runs the admin UI's shared safe-json.js under GraalJS and checks what safeParseJson returns. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SafeJsonScriptTest {
    private lateinit var context: Context
    private lateinit var roundTrip: Value

    @BeforeAll
    fun setUp() {
        val script = AdminResource::class.java.getResourceAsStream("safe-json.js")!!
            .use { String(it.readBytes(), Charsets.UTF_8) }
        context = Context.newBuilder("js").option("engine.WarnInterpreterOnly", "false").build()
        context.eval("js", script)
        roundTrip = context.eval("js", "(text) => JSON.stringify(safeParseJson(text))")
    }

    @AfterAll
    fun tearDown() {
        context.close()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun parses(
        @Suppress("UNUSED_PARAMETER") name: String,
        input: String,
        expected: String
    ) {
        assertEquals(expected, roundTrip.execute(input).asString())
    }

    @Test
    fun leavesDecimalsAndExponentsAsNumbers() {
        val types = context.eval("js", "(t) => { const o = safeParseJson(t); return typeof o.d + ',' + typeof o.e; }")
        assertEquals("number,number", types.execute("""{"d":1.12345678901234567890,"e":12345678901234567890e2}""").asString())
    }

    @Test
    @Timeout(10)
    fun handlesLongStringsOfEscapedQuotes() {
        val input = """{"s":"""" + """\"x\"""".repeat(200_000) + """","id":12345678901234567890}"""
        val parsed = roundTrip.execute(input).asString()
        assertTrue(parsed.endsWith(""","id":"12345678901234567890"}"""), parsed.takeLast(60))
    }

    fun cases(): List<Arguments> =
        listOf(
            Arguments.of(
                "integer inside escaped JSON is left alone",
                """{"input":"{\"orderId\":12345678901234567890}","id":12345678901234567890}""",
                """{"input":"{\"orderId\":12345678901234567890}","id":"12345678901234567890"}""",
            ),
            Arguments.of("safe 16-digit integer stays a number", """{"a":1234567890123456}""", """{"a":1234567890123456}"""),
            Arguments.of(
                "MAX_SAFE_INTEGER stays a number, the next integer is quoted",
                """[9007199254740991,9007199254740992]""",
                """[9007199254740991,"9007199254740992"]""",
            ),
            Arguments.of("large integer in an array", """{"ids":[12345678901234567890,1]}""", """{"ids":["12345678901234567890",1]}"""),
            Arguments.of("negative large integer", """{"n":-12345678901234567890}""", """{"n":"-12345678901234567890"}"""),
            Arguments.of("other values are unchanged", """{"s":"a","b":true,"z":null,"k":42}""", """{"s":"a","b":true,"z":null,"k":42}"""),
        )
}
