package dev.eventk.arch.hex.adapter.common

import dev.eventk.arch.hex.port.BatchEventListener
import dev.eventk.arch.hex.port.Bookmark
import dev.eventk.arch.hex.port.EventListener
import dev.eventk.arch.hex.port.MultiStreamTypeEventListener
import dev.eventk.arch.hex.port.SingleEventListener
import dev.eventk.arch.hex.port.SingleStreamTypeBatchEventListener
import dev.eventk.arch.hex.port.SingleStreamTypeEventListener
import dev.eventk.store.api.EventEnvelope
import dev.eventk.store.api.StreamType
import dev.eventk.store.impl.memory.InMemoryEventStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class StartJobTest {
    private object TestStreamType : StreamType<String, String> {
        override val id = "test"
    }

    private class InMemoryBookmark : Bookmark {
        private val positions = mutableMapOf<String, Long>()
        override fun get(id: String) = positions[id] ?: 0L
        override fun set(id: String, value: Long) {
            positions[id] = value
        }
    }

    private val noopObserver = object : Observer {
        override fun started(eventListener: EventListener) = Unit
        override fun finished(eventListener: EventListener) = Unit
        override fun envelopeCompleted(eventListener: SingleEventListener, envelope: EventEnvelope<Any, Any>) = Unit
        override fun envelopeFailed(eventListener: SingleEventListener, envelope: EventEnvelope<Any, Any>, t: Throwable, backoff: Duration) = Unit
        override fun failed(eventListener: EventListener, t: Throwable, backoff: Duration) = Unit
    }

    @Test
    fun `single stream type listener receives appended events`() = runTest(timeout = 5.seconds) {
        // given
        val received = CompletableDeferred<EventEnvelope<String, String>>()
        val listener = object : SingleStreamTypeEventListener<String, String> {
            override val id = "test-listener"
            override val streamType: StreamType<String, String> = TestStreamType
            override fun listen(envelope: EventEnvelope<String, String>) {
                received.complete(envelope)
            }
        }
        val store = InMemoryEventStore { registerStreamType(TestStreamType) }
        store.withStreamType(TestStreamType).appendStream("stream-1", 0, listOf("hello"))

        val scope = CoroutineScope(Dispatchers.Default)
        scope.launchListener(
            eventListener = listener,
            eventStore = store,
            bookmark = InMemoryBookmark(),
            observer = noopObserver,
            template = EventBatchTemplate.NoOp(),
            backoff = BackoffStrategy.Constant(5.seconds),
            readBatchSize = 10,
        ) { false }

        // when
        advanceTimeBy(1.seconds)
        val envelope = received.await()

        // then
        assertEquals("hello", envelope.event)
    }

    @Test
    fun `single stream type listener fails`() = runTest(timeout = 5.seconds) {
        // given
        val failedEnvelopeFuture = CompletableDeferred<EventEnvelope<Any, Any>>()
        val listener = object : SingleStreamTypeEventListener<String, String> {
            override val id = "test-listener"
            override val streamType: StreamType<String, String> = TestStreamType
            override fun listen(envelope: EventEnvelope<String, String>) {
                throw RuntimeException("test")
            }
        }
        val store = InMemoryEventStore { registerStreamType(TestStreamType) }
        store.withStreamType(TestStreamType).appendStream("stream-1", 0, listOf("hello"))

        val scope = CoroutineScope(Dispatchers.Default)
        scope.launchListener(
            eventListener = listener,
            eventStore = store,
            bookmark = InMemoryBookmark(),
            observer = object : Observer {
                override fun started(eventListener: EventListener) = Unit
                override fun finished(eventListener: EventListener) = Unit
                override fun envelopeCompleted(eventListener: SingleEventListener, envelope: EventEnvelope<Any, Any>) = Unit
                override fun envelopeFailed(eventListener: SingleEventListener, envelope: EventEnvelope<Any, Any>, t: Throwable, backoff: Duration) {
                    failedEnvelopeFuture.complete(envelope)
                }
                override fun failed(eventListener: EventListener, t: Throwable, backoff: Duration) = Unit
            },
            template = EventBatchTemplate.NoOp(),
            backoff = BackoffStrategy.Constant(5.seconds),
            readBatchSize = 10,
        ) { false }

        // when
        advanceTimeBy(1.seconds)
        val failedEnvelope = failedEnvelopeFuture.await()

        // then
        assertEquals("stream-1", failedEnvelope.streamId)
    }

    @Test
    fun `single stream type listener retries after listen throws a non-runtime exception`() = runTest(timeout = 5.seconds) {
        // given
        val failure = CompletableDeferred<Throwable>()
        val received = CompletableDeferred<EventEnvelope<String, String>>()
        var attempts = 0
        val listener = object : SingleStreamTypeEventListener<String, String> {
            override val id = "test-listener"
            override val streamType: StreamType<String, String> = TestStreamType
            override fun listen(envelope: EventEnvelope<String, String>) {
                if (attempts++ == 0) throw Exception("checked")
                received.complete(envelope)
            }
        }
        val store = InMemoryEventStore { registerStreamType(TestStreamType) }
        store.withStreamType(TestStreamType).appendStream("stream-1", 0, listOf("hello"))

        val scope = CoroutineScope(Dispatchers.Default)
        scope.launchListener(
            eventListener = listener,
            eventStore = store,
            bookmark = InMemoryBookmark(),
            observer = object : Observer by noopObserver {
                override fun envelopeFailed(eventListener: SingleEventListener, envelope: EventEnvelope<Any, Any>, t: Throwable, backoff: Duration) {
                    failure.complete(t)
                }
            },
            template = EventBatchTemplate.NoOp(),
            backoff = BackoffStrategy.Constant(10.milliseconds),
            readBatchSize = 10,
        ) { false }

        // when
        val envelope = received.await()

        // then
        assertEquals("checked", failure.await().message)
        assertEquals("hello", envelope.event)
        scope.cancel()
    }

    @Test
    fun `single stream type listener retries after reading its position throws a non-runtime exception`() = runTest(timeout = 5.seconds) {
        // given
        val failure = CompletableDeferred<Throwable>()
        val received = CompletableDeferred<EventEnvelope<String, String>>()
        val listener = object : SingleStreamTypeEventListener<String, String> {
            override val id = "test-listener"
            override val streamType: StreamType<String, String> = TestStreamType
            override fun listen(envelope: EventEnvelope<String, String>) {
                received.complete(envelope)
            }
        }
        val bookmark = object : Bookmark {
            private val delegate = InMemoryBookmark()
            private var reads = 0
            override fun get(id: String): Long {
                if (reads++ == 0) throw Exception("checked")
                return delegate.get(id)
            }
            override fun set(id: String, value: Long) = delegate.set(id, value)
        }
        val store = InMemoryEventStore { registerStreamType(TestStreamType) }
        store.withStreamType(TestStreamType).appendStream("stream-1", 0, listOf("hello"))

        val scope = CoroutineScope(Dispatchers.Default)
        scope.launchListener(
            eventListener = listener,
            eventStore = store,
            bookmark = bookmark,
            observer = object : Observer by noopObserver {
                override fun failed(eventListener: EventListener, t: Throwable, backoff: Duration) {
                    failure.complete(t)
                }
            },
            template = EventBatchTemplate.NoOp(),
            backoff = BackoffStrategy.Constant(10.milliseconds),
            readBatchSize = 10,
        ) { false }

        // when
        val envelope = received.await()

        // then
        assertEquals("checked", failure.await().message)
        assertEquals("hello", envelope.event)
        scope.cancel()
    }

    @Test
    fun `batch listener retries after listen throws a non-runtime exception`() = runTest(timeout = 5.seconds) {
        // given
        val failure = CompletableDeferred<Throwable>()
        val received = CompletableDeferred<List<EventEnvelope<String, String>>>()
        var attempts = 0
        val listener = object : SingleStreamTypeBatchEventListener<String, String> {
            override val id = "batch-listener"
            override val streamType: StreamType<String, String> = TestStreamType
            override fun listen(envelopes: List<EventEnvelope<String, String>>) {
                if (attempts++ == 0) throw Exception("checked")
                received.complete(envelopes)
            }
        }
        val store = InMemoryEventStore { registerStreamType(TestStreamType) }
        store.withStreamType(TestStreamType).appendStream("stream-1", 0, listOf("hello"))

        val scope = CoroutineScope(Dispatchers.Default)
        scope.launchBatchListener(
            eventListener = listener,
            eventStore = store,
            bookmark = InMemoryBookmark(),
            observer = object : Observer by noopObserver {
                override fun batchFailed(eventListener: BatchEventListener, envelopes: List<EventEnvelope<Any, Any>>, t: Throwable, backoff: Duration) {
                    failure.complete(t)
                }
            },
            template = EventBatchTemplate.NoOp(),
            backoff = BackoffStrategy.Constant(10.milliseconds),
            readBatchSize = 10,
            writeBatchSize = 10,
            batchTimeout = 50.milliseconds,
        ) { false }

        // when
        val envelopes = received.await()

        // then
        assertEquals("checked", failure.await().message)
        assertEquals(listOf("hello"), envelopes.map { it.event })
        scope.cancel()
    }

    @Test
    fun `multi stream type listener receives appended events`() = runTest(timeout = 5.seconds) {
        // given
        val received = CompletableDeferred<EventEnvelope<String, String>>()
        val listener = object : MultiStreamTypeEventListener<String, String> {
            override val id = "multi-listener"
            override val streamTypes = listOf(TestStreamType)
            override fun listen(envelope: EventEnvelope<String, String>) {
                received.complete(envelope)
            }
        }
        val store = InMemoryEventStore { registerStreamType(TestStreamType) }
        store.withStreamType(TestStreamType).appendStream("stream-1", 0, listOf("hello"))

        val scope = CoroutineScope(Dispatchers.Default)
        scope.launchListener(
            eventListener = listener,
            eventStore = store,
            bookmark = InMemoryBookmark(),
            observer = noopObserver,
            template = EventBatchTemplate.NoOp(),
            backoff = BackoffStrategy.Constant(5.seconds),
            readBatchSize = 10,
        ) { false }

        // when
        advanceTimeBy(1.seconds)
        val envelope = received.await()

        // then
        assertEquals("hello", envelope.event)
    }
}
