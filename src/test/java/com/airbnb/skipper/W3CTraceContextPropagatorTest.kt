package com.airbnb.skipper

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class W3CTraceContextPropagatorTest {
    private class ThreadLocalStorage : TraceContextStorage {
        private val map = ThreadLocal.withInitial { HashMap<String, String>() }

        override fun get(key: String): String? = map.get()[key]

        override fun put(
            key: String,
            value: String,
        ) {
            map.get()[key] = value
        }

        override fun remove(key: String) {
            map.get().remove(key)
        }
    }

    @Test
    fun capturesAndRestoresW3cTraceContextAcrossThreadsWithoutLeaking() {
        val storage = ThreadLocalStorage()
        val traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        storage.put(W3CTraceContextPropagator.TRACEPARENT, traceparent)
        storage.put(W3CTraceContextPropagator.TRACESTATE, "vendor=val")
        storage.put(W3CTraceContextPropagator.BAGGAGE, "userId=u-123")
        storage.put(W3CTraceContextPropagator.TRACE_ID_CAMEL, "4bf92f3577b34da6a3ce929d0e0e4736")
        storage.put("unrelatedKey", "should-not-capture")

        val propagator = W3CTraceContextPropagator(storage = storage)
        val snapshot = propagator.capture()

        val executor = Executors.newSingleThreadExecutor()
        try {
            val result =
                executor.submit<List<String?>> {
                    storage.put(W3CTraceContextPropagator.TRACE_ID_CAMEL, "prior-trace-id")
                    val inside =
                        snapshot.activate().use {
                            listOf(
                                storage.get(W3CTraceContextPropagator.TRACEPARENT),
                                storage.get(W3CTraceContextPropagator.TRACESTATE),
                                storage.get(W3CTraceContextPropagator.BAGGAGE),
                                storage.get(W3CTraceContextPropagator.TRACE_ID_CAMEL),
                                storage.get("unrelatedKey"),
                            )
                        }
                    // Previous thread-local state on worker thread must be restored after close()
                    assertNull(storage.get(W3CTraceContextPropagator.TRACEPARENT))
                    assertEquals("prior-trace-id", storage.get(W3CTraceContextPropagator.TRACE_ID_CAMEL))
                    inside
                }.get()

            assertEquals(traceparent, result[0])
            assertEquals("vendor=val", result[1])
            assertEquals("userId=u-123", result[2])
            assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", result[3])
            assertNull(result[4])
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun returnsNoopWhenNoTraceKeysPresent() {
        val propagator = W3CTraceContextPropagator(storage = ThreadLocalStorage())
        assertSame(ContextSnapshot.NOOP, propagator.capture())
    }

    @Test
    fun invokesCustomExtraExtractorAndActivatorScope() {
        val storage = ThreadLocalStorage()
        val closed = AtomicBoolean(false)
        val propagator =
            W3CTraceContextPropagator(
                storage = storage,
                extraExtractor = { mapOf("otel.span" to "span-99") },
                extraActivator = { captured ->
                    assertEquals("span-99", captured["otel.span"])
                    AutoCloseable { closed.set(true) }
                },
            )

        val snapshot = propagator.capture()
        snapshot.activate().use {
            assertEquals("span-99", storage.get("otel.span"))
        }
        assertTrue(closed.get())
        assertNull(storage.get("otel.span"))
    }
}
