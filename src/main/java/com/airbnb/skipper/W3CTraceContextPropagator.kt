package com.airbnb.skipper

import java.util.Collections
import org.slf4j.MDC

/**
 * Abstraction over thread-local key-value storage (defaults to SLF4J [MDC]).
 */
interface TraceContextStorage {
    fun get(key: String): String?

    fun put(
        key: String,
        value: String,
    )

    fun remove(key: String)

    object Slf4jMdc : TraceContextStorage {
        override fun get(key: String): String? = MDC.get(key)

        override fun put(
            key: String,
            value: String,
        ) = MDC.put(key, value)

        override fun remove(key: String) = MDC.remove(key)
    }
}

/**
 * A [ContextPropagator] for W3C Trace Context (`traceparent`, `tracestate`, `baggage`) and
 * common OpenTelemetry / SLF4J MDC correlation keys (`traceId`, `spanId`, `trace_id`, `span_id`).
 *
 * Designed for zero-dependency OpenTelemetry compatibility: captures the active trace-context keys
 * from [storage] (SLF4J [MDC] by default, plus an optional custom [extraExtractor]) before Skipper
 * dispatches across coroutine or executor thread boundaries, activates them on the worker thread,
 * and restores the previous thread-local state when closed.
 */
class W3CTraceContextPropagator(
    private val keys: Set<String> = DEFAULT_KEYS,
    private val storage: TraceContextStorage = TraceContextStorage.Slf4jMdc,
    private val extraExtractor: (() -> Map<String, String>)? = null,
    private val extraActivator: ((Map<String, String>) -> AutoCloseable)? = null,
) : ContextPropagator {
    override fun capture(): ContextSnapshot {
        val captured = LinkedHashMap<String, String>()
        for (key in keys) {
            val value = storage.get(key)
            if (value != null) {
                captured[key] = value
            }
        }
        val extra = extraExtractor?.invoke()
        if (extra != null) {
            for ((k, v) in extra) {
                captured[k] = v
            }
        }
        if (captured.isEmpty()) {
            return ContextSnapshot.NOOP
        }
        return Snapshot(Collections.unmodifiableMap(captured), storage, extraActivator)
    }

    private class Snapshot(
        private val captured: Map<String, String>,
        private val storage: TraceContextStorage,
        private val extraActivator: ((Map<String, String>) -> AutoCloseable)?,
    ) : ContextSnapshot {
        override fun activate(): AutoCloseable {
            val previous = HashMap<String, String?>(captured.size)
            for ((key, value) in captured) {
                previous[key] = storage.get(key)
                storage.put(key, value)
            }
            val extraScope = extraActivator?.invoke(captured)
            return AutoCloseable {
                try {
                    extraScope?.close()
                } finally {
                    for ((key, oldValue) in previous) {
                        if (oldValue == null) {
                            storage.remove(key)
                        } else {
                            storage.put(key, oldValue)
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val TRACEPARENT = "traceparent"
        const val TRACESTATE = "tracestate"
        const val BAGGAGE = "baggage"
        const val TRACE_ID_CAMEL = "traceId"
        const val SPAN_ID_CAMEL = "spanId"
        const val TRACE_ID_SNAKE = "trace_id"
        const val SPAN_ID_SNAKE = "span_id"

        @JvmField
        val DEFAULT_KEYS: Set<String> =
            setOf(
                TRACEPARENT,
                TRACESTATE,
                BAGGAGE,
                TRACE_ID_CAMEL,
                SPAN_ID_CAMEL,
                TRACE_ID_SNAKE,
                SPAN_ID_SNAKE,
            )

        @JvmStatic
        fun defaultPropagator(): W3CTraceContextPropagator = W3CTraceContextPropagator()
    }
}
