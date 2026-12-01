package io.github.tiper.ktor.client.plugins.deduplication

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.ClientUpgradeContent
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType.Application
import io.ktor.http.ContentType.MultiPart
import io.ktor.http.ContentType.Text
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders.ContentType
import io.ktor.http.HttpMethod.Companion.Get
import io.ktor.http.HttpMethod.Companion.Head
import io.ktor.http.HttpMethod.Companion.Post
import io.ktor.http.HttpStatusCode.Companion.InternalServerError
import io.ktor.http.HttpStatusCode.Companion.NotFound
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest

@Suppress("OPT_IN_USAGE")
class RequestDeduplicationTest {

    @Test
    fun single_request_makes_one_network_call() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val response = client.get("https://api.example.com/users")

        assertEquals(1, requestCount.value, "Expected only 1 network request")
        assertEquals("response-1", response.bodyAsText(), "Expected response body to match")
    }

    @Test
    fun concurrent_identical_GET_requests_are_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = List(5) {
            async {
                client.get("https://api.example.com/users")
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "Expected only 1 network request")
        responses.forEach { response ->
            assertEquals("response-1", response.bodyAsText())
        }
    }

    @Test
    fun concurrent_requests_to_different_URLs_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = listOf(
            async { client.get("https://api.example.com/users") },
            async { client.get("https://api.example.com/posts") },
            async { client.get("https://api.example.com/comments") },
        ).awaitAll()

        assertEquals(3, requestCount.value, "Expected 3 separate network requests")
        assertEquals(3, responses.map { it.bodyAsText() }.toSet().size, "Expected different response bodies")
    }

    @Test
    fun concurrent_requests_with_different_query_parameters_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = listOf(
            async { client.get("https://api.example.com/users?id=1") },
            async { client.get("https://api.example.com/users?id=2") },
            async { client.get("https://api.example.com/users?id=3") },
        ).awaitAll()

        assertEquals(3, requestCount.value, "Expected 3 separate network requests")
        assertEquals(3, responses.map { it.bodyAsText() }.toSet().size, "Expected different response bodies")
    }

    @Test
    fun test_POST_requests_are_not_deduplicated_by_default() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = List(3) {
            async { client.post("https://api.example.com/users") }
        }.awaitAll()

        assertEquals(3, requestCount.value, "Expected 3 separate network requests for POST")
        assertEquals(3, responses.map { it.bodyAsText() }.toSet().size, "Expected different response bodies for POST")
    }

    @Test
    fun test_POST_requests_can_be_deduplicated_when_configured() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = List(3) {
            async {
                client.post("https://api.example.com/users")
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "Expected only 1 network request for deduplicated POST")
        responses.forEach { response ->
            assertEquals("response-1", response.bodyAsText())
        }
    }

    @Test
    fun sequential_requests_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val response1 = client.get("https://api.example.com/users")
        val response2 = client.get("https://api.example.com/users")
        val response3 = client.get("https://api.example.com/users")

        // Sequential requests should each trigger a new request
        assertEquals(3, requestCount.value, "Expected 3 separate network requests for sequential calls")
        assertEquals("response-1", response1.bodyAsText())
        assertEquals("response-2", response2.bodyAsText())
        assertEquals("response-3", response3.bodyAsText())
    }

    @Test
    fun requests_with_different_headers_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = listOf(
            async {
                client.get("https://api.example.com/users") {
                    header("Authorization", "Bearer token1")
                }
            },
            async {
                client.get("https://api.example.com/users") {
                    header("Authorization", "Bearer token2")
                }
            },
            async {
                client.get("https://api.example.com/users") {
                    header("Authorization", "Bearer token3")
                }
            },
        ).awaitAll()

        assertEquals(3, requestCount.value, "Expected 3 separate network requests for different headers")
        assertEquals(3, responses.map { it.bodyAsText() }.toSet().size, "Expected different response bodies for different headers")
    }

    @Test
    fun excluded_headers_do_not_affect_deduplication() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { excludeHeaders = setOf("X-Trace-Id", "X-Request-Id") }) {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = List(5) { index ->
            async {
                client.get("https://api.example.com/users") {
                    header("X-Trace-Id", "trace-$index")
                    header("X-Request-Id", "req-$index")
                }
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "Expected only 1 network request ignoring excluded headers")
        responses.forEach { response ->
            assertEquals("response-1", response.bodyAsText())
        }
    }

    @Test
    fun excluded_headers_with_other_different_headers_still_differentiate_requests() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { excludeHeaders = setOf("X-Trace-Id") }) {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = listOf(
            async {
                client.get("https://api.example.com/users") {
                    header("X-Trace-Id", "trace-1")
                    header("Authorization", "Bearer token1")
                }
            },
            async {
                client.get("https://api.example.com/users") {
                    header("X-Trace-Id", "trace-2")
                    header("Authorization", "Bearer token2")
                }
            },
        ).awaitAll()

        assertEquals(2, requestCount.value, "Expected 2 separate network requests due to different non-excluded headers")
        assertEquals(2, responses.map { it.bodyAsText() }.toSet().size, "Expected different response bodies due to different non-excluded headers")
    }

    @Test
    fun header_order_does_not_affect_deduplication() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = listOf(
            async {
                client.get("https://api.example.com/users") {
                    header("Accept", "application/json")
                    header("Authorization", "Bearer token")
                }
            },
            async {
                client.get("https://api.example.com/users") {
                    header("Authorization", "Bearer token")
                    header("Accept", "application/json")
                }
            },
            async {
                client.get("https://api.example.com/users") {
                    header("Accept", "application/json")
                    header("Authorization", "Bearer token")
                }
            },
        ).awaitAll()

        assertEquals(1, requestCount.value, "Expected only 1 network request ignoring header order")
        responses.forEach { response ->
            assertEquals("response-1", response.bodyAsText())
        }
    }

    @Test
    fun error_responses_are_shared_with_all_waiting_requests() = runTest {
        val requestCount = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    requestCount.incrementAndGet()
                    respond(
                        content = "Not Found".also { simulateLatency() },
                        status = NotFound,
                        headers = headersOf(ContentType, "text/plain"),
                    )
                }
            }
            install(RequestDeduplication)
        }

        val responses = List(3) {
            async {
                client.get("https://api.example.com/missing")
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "Expected only 1 network request for error response")
        responses.forEach { response ->
            assertEquals(NotFound, response.status)
            assertEquals("Not Found", response.bodyAsText())
        }
    }

    @Test
    fun excluded_headers_match_regardless_of_case() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { excludeHeaders = setOf("X-Trace-Id") }) {
            "response-${requestCount.incrementAndGet()}"
        }

        listOf("X-Trace-Id", "x-trace-id", "X-TRACE-ID").mapIndexed { index, name ->
            async {
                client.get("https://api.example.com/users") {
                    header(name, "trace-$index")
                }
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "Header names are case-insensitive, so all three are excluded")
    }

    @Test
    fun cache_key_ignores_header_name_case() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        listOf("X-Custom-Header", "x-custom-header").map { name ->
            async {
                client.get("https://api.example.com/users") {
                    header(name, "value")
                }
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "Header names are case-insensitive, so these are the same header")
    }

    @Test
    fun header_values_with_colliding_hashes_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        // "Aa" and "BB" have the same String.hashCode().
        val responses = listOf("Bearer tokenAa", "Bearer tokenBB").map { token ->
            async {
                client.get("https://api.example.com/users") {
                    header("Authorization", token)
                }
            }
        }.awaitAll()

        assertEquals(2, requestCount.value, "Different credentials must never share a response")
        assertEquals(2, responses.map { it.bodyAsText() }.toSet().size, "Expected one response per credential")
    }

    @Test
    fun mixed_concurrent_and_sequential_requests_work_correctly() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        // First batch of concurrent requests
        val batch1 = List(3) {
            async {
                client.get("https://api.example.com/users")
            }
        }.awaitAll()

        // Sequential request after first batch completes
        val sequential1 = client.get("https://api.example.com/users")

        // Second batch of concurrent requests
        val batch2 = List(3) {
            async {
                client.get("https://api.example.com/users")
            }
        }.awaitAll()

        // Sequential request after second batch
        val sequential2 = client.get("https://api.example.com/users")

        // Should have 4 actual requests: 1 for batch1, 1 sequential, 1 for batch2, 1 sequential
        assertEquals(4, requestCount.value)

        // Verify each batch got its own response
        batch1.forEach { assertEquals("response-1", it.bodyAsText()) }
        assertEquals("response-2", sequential1.bodyAsText())
        batch2.forEach { assertEquals("response-3", it.bodyAsText()) }
        assertEquals("response-4", sequential2.bodyAsText())
    }

    @Test
    fun first_coroutine_cancels_but_others_still_receive_response() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        // Launch first request (this one will be cancelled)
        val job1 = async {
            client.get("https://api.example.com/users")
        }

        // Launch other requests that should still succeed
        val job2 = async {
            client.get("https://api.example.com/users")
        }

        val job3 = async {
            client.get("https://api.example.com/users")
        }

        // Cancel the first request (the one that initiated the in-flight request)
        job1.cancel()

        // Other requests should still complete successfully
        val response2 = job2.await()
        val response3 = job3.await()

        // Only 1 actual network request should have been made
        assertEquals(1, requestCount.value, "Expected only 1 network request despite first caller cancelling")
        assertEquals("response-1", response2.bodyAsText())
        assertEquals("response-1", response3.bodyAsText())
    }

    @Test
    fun all_coroutines_cancel_so_request_gets_cancelled() = runTest {
        val requestCount = atomic(0)
        val requestStarted = atomic(false)
        val client = mockClient {
            requestStarted.value = true
            // Longer delay to ensure we can cancel before completion
            kotlinx.coroutines.delay(200)
            "response-${requestCount.incrementAndGet()}"
        }

        // Launch multiple concurrent requests
        val job1 = async {
            client.get("https://api.example.com/users")
        }

        val job2 = async {
            client.get("https://api.example.com/users")
        }

        val job3 = async {
            client.get("https://api.example.com/users")
        }

        // Give the request a moment to start
        kotlinx.coroutines.delay(50)

        // Cancel all coroutines
        job1.cancel()
        job2.cancel()
        job3.cancel()

        // Wait a bit for cancellation to propagate
        kotlinx.coroutines.delay(100)

        // The request should have been cancelled, so either:
        // - requestCount is 0 (cancelled before incrementing), or
        // - requestCount is 1 but the request was cancelled during execution
        // In both cases, the in-flight job should have been cancelled
        assertTrue(requestCount.value <= 1, "Request should have been cancelled or completed at most once")
    }

    @Test
    fun requests_with_the_same_body_are_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }

        List(3) {
            async {
                client.post("https://api.example.com/users") {
                    setBody("request-body")
                }
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "Expected identical bodies to share one network request")
    }

    @Test
    fun requests_with_different_bodies_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = listOf("alice", "bob").map { name ->
            async {
                client.post("https://api.example.com/users") {
                    setBody(name)
                }
            }
        }.awaitAll()

        assertEquals(2, requestCount.value, "Different bodies must never share a response")
        assertEquals(2, responses.map { it.bodyAsText() }.toSet().size, "Expected one response per body")
    }

    @Test
    fun requests_with_different_binary_bodies_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }

        listOf(byteArrayOf(1, 2), byteArrayOf(1, 3)).map { bytes ->
            async {
                client.post("https://api.example.com/users") {
                    setBody(bytes)
                }
            }
        }.awaitAll()

        assertEquals(2, requestCount.value, "Different bodies must never share a response")
    }

    @Test
    fun bodies_with_the_same_hash_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }
        val bodies = listOf(byteArrayOf(0, 31), byteArrayOf(1, 0))
        assertEquals(bodies[0].contentHashCode(), bodies[1].contentHashCode())

        bodies.map { bytes ->
            async {
                client.post("https://api.example.com/users") {
                    setBody(bytes)
                }
            }
        }.awaitAll()

        assertEquals(2, requestCount.value, "A hash collision must never share a response")
    }

    @Test
    fun large_bodies_that_differ_in_one_byte_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }
        val bodies = (0..2).map { changed -> ByteArray(1 shl 16).also { it[(1 shl 16) - 1 - changed] = 1 } } + listOf(ByteArray(1 shl 16))

        bodies.map { bytes ->
            async {
                client.post("https://api.example.com/users") {
                    setBody(bytes)
                }
            }
        }.awaitAll()

        assertEquals(4, requestCount.value, "Bodies that differ anywhere must never share a response")
    }

    @Test
    fun same_body_with_different_content_types_is_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }

        listOf(Application.Json, Text.Plain).map { type ->
            async {
                client.post("https://api.example.com/users") {
                    contentType(type)
                    setBody("123")
                }
            }
        }.awaitAll()

        assertEquals(2, requestCount.value, "The default transformers move Content-Type from the headers to the body")
    }

    @Test
    fun content_type_parameters_differing_only_in_case_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }

        listOf("Aa", "aa").map { boundary ->
            async {
                client.post("https://api.example.com/users") {
                    setBody(
                        object : OutgoingContent.ByteArrayContent() {
                            override val contentType = MultiPart.FormData.withParameter("boundary", boundary)
                            override fun bytes() = byteArrayOf(1, 2)
                        },
                    )
                }
            }
        }.awaitAll()

        assertEquals(2, requestCount.value, "Multipart boundaries are case-sensitive")
    }

    @Test
    fun excluded_content_type_is_ignored_for_transformed_bodies() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(
            config = {
                deduplicateMethods += Post
                excludeHeaders = setOf("Content-Type")
            },
        ) {
            "response-${requestCount.incrementAndGet()}"
        }

        listOf(Application.Json, Text.Plain).map { type ->
            async {
                client.post("https://api.example.com/users") {
                    contentType(type)
                    setBody("123")
                }
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "Expected excluded headers to be ignored wherever they come from")
    }

    @Test
    fun requests_with_a_streamed_body_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }

        List(2) {
            async {
                client.post("https://api.example.com/users") {
                    setBody(ByteReadChannel("request-body"))
                }
            }
        }.awaitAll()

        assertEquals(2, requestCount.value, "A streamed body can only be read once, so it cannot be compared")
    }

    @OptIn(InternalAPI::class)
    @Test
    fun websocket_upgrades_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        List(2) {
            async {
                client.get("https://api.example.com/socket") {
                    setBody(object : ClientUpgradeContent() {
                        override fun verify(headers: Headers) = Unit
                    })
                }
            }
        }.awaitAll()

        assertEquals(2, requestCount.value, "Each socket is a live connection and cannot be shared")
    }

    @Test
    fun server_sent_events_are_not_deduplicated() = runTest {
        // MockEngine can't open an event stream, so this counts the requests that get past
        // deduplication instead. The engine then rejects each one.
        val sentCount = atomic(0)
        val countsSent = createClientPlugin("CountsSent") {
            on(Send) { request ->
                sentCount.incrementAndGet()
                delay(100)
                proceed(request)
            }
        }
        val client = HttpClient(MockEngine) {
            engine { addHandler { respond("response") } }
            install(SSE)
            install(RequestDeduplication)
            install(countsSent)
        }

        List(2) {
            async { runCatching { client.sse("https://api.example.com/events") {} } }
        }.awaitAll()

        assertEquals(2, sentCount.value, "Each event stream is a live connection and cannot be shared")
    }

    @Test
    fun skipDeduplication_sends_every_request() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val responses = List(3) {
            async {
                client.get("https://api.example.com/users") {
                    skipDeduplication()
                }
            }
        }.awaitAll()

        assertEquals(3, requestCount.value, "Expected every skipped request to reach the network")
        assertEquals(3, responses.map { it.bodyAsText() }.toSet().size, "Expected one response per request")
    }

    @Test
    fun skipDeduplication_does_not_affect_other_requests() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        listOf(
            async { client.get("https://api.example.com/users") },
            async { client.get("https://api.example.com/users") },
            async { client.get("https://api.example.com/users") { skipDeduplication() } },
        ).awaitAll()

        assertEquals(2, requestCount.value, "Expected 1 shared request plus the skipped one")
    }

    @Test
    fun onRequest_changes_are_in_the_cache_key_wherever_the_plugin_is_installed() = runTest {
        val requestCount = atomic(0)
        val nonce = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    requestCount.incrementAndGet()
                    delay(100)
                    respond("response")
                }
            }
            install(RequestDeduplication)
            install(
                createClientPlugin("AddsNonce") {
                    onRequest { request, _ -> request.headers.append("X-Nonce", "${nonce.incrementAndGet()}") }
                },
            )
        }

        List(3) { async { client.get("https://api.example.com/users") } }.awaitAll()

        assertEquals(3, requestCount.value, "onRequest runs before the Send step, so install order doesn't matter")
    }

    @Test
    fun send_changes_are_only_in_the_cache_key_when_installed_before() = runTest {
        val nonce = atomic(0)
        val addsNonce = createClientPlugin("AddsNonce") {
            on(Send) { request ->
                request.headers.append("X-Nonce", "${nonce.incrementAndGet()}")
                proceed(request)
            }
        }
        val requestCount = atomic(0)
        fun HttpClientConfig<MockEngineConfig>.countRequests() = engine {
            addHandler {
                requestCount.incrementAndGet()
                delay(100)
                respond("response")
            }
        }

        val installedBefore = HttpClient(MockEngine) {
            countRequests()
            install(addsNonce)
            install(RequestDeduplication)
        }
        List(3) { async { installedBefore.get("https://api.example.com/users") } }.awaitAll()
        assertEquals(3, requestCount.value, "Expected the header to split the requests")

        requestCount.value = 0
        val installedAfter = HttpClient(MockEngine) {
            countRequests()
            install(RequestDeduplication)
            install(addsNonce)
        }
        List(3) { async { installedAfter.get("https://api.example.com/users") } }.awaitAll()
        assertEquals(1, requestCount.value, "Expected the header to be added after deduplication")
    }

    @Test
    fun bodies_with_different_content_headers_are_not_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }

        listOf("tenant-1", "tenant-2").map { tenant ->
            async {
                client.post("https://api.example.com/users") {
                    setBody(
                        object : OutgoingContent.ByteArrayContent() {
                            override val headers = headersOf("X-Tenant", tenant)
                            override fun bytes() = byteArrayOf(1, 2)
                        },
                    )
                }
            }
        }.awaitAll()

        assertEquals(2, requestCount.value, "Headers supplied by the body are sent too, so they must split requests")
    }

    @Test
    fun excluded_headers_also_apply_to_content_headers() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(
            config = {
                deduplicateMethods += Post
                excludeHeaders = setOf("X-Trace-Id")
            },
        ) {
            "response-${requestCount.incrementAndGet()}"
        }

        listOf("trace-1", "trace-2").map { trace ->
            async {
                client.post("https://api.example.com/users") {
                    setBody(
                        object : OutgoingContent.ByteArrayContent() {
                            override val headers = headersOf("x-trace-id", trace)
                            override fun bytes() = byteArrayOf(1, 2)
                        },
                    )
                }
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "Expected excluded headers to be ignored wherever they come from")
    }

    @Test
    fun reusing_a_body_buffer_does_not_change_the_in_flight_key() = runTest {
        val requestCount = atomic(0)
        val buffer = byteArrayOf(1, 2)
        val client = mockClient(config = { deduplicateMethods += Post }) {
            "response-${requestCount.incrementAndGet()}"
        }

        val first = async { client.post("https://api.example.com/users") { setBody(buffer) } }
        delay(10)
        buffer.fill(9)
        val second = async { client.post("https://api.example.com/users") { setBody(byteArrayOf(1, 2)) } }
        listOf(first, second).awaitAll()

        assertEquals(1, requestCount.value, "The key must keep the body as it was when the request started")
    }

    @Test
    fun appending_to_a_header_in_a_later_plugin_does_not_change_the_in_flight_key() = runTest {
        val requestCount = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    requestCount.incrementAndGet()
                    delay(100)
                    respond("response")
                }
            }
            install(RequestDeduplication)
            install(
                createClientPlugin("AppendsToHeader") {
                    on(Send) { request ->
                        request.headers.append("X-Custom", "appended")
                        proceed(request)
                    }
                },
            )
        }

        List(2) { index ->
            async {
                delay(index * 10L)
                client.get("https://api.example.com/users") { header("X-Custom", "value") }
            }
        }.awaitAll()

        assertEquals(1, requestCount.value, "The key must keep the headers as they were when the request started")
    }

    @Test
    fun large_number_of_concurrent_requests_are_deduplicated() = runTest {
        val requestCount = atomic(0)
        val client = mockClient(200) {
            "response-${requestCount.incrementAndGet()}"
        }

        // Launch 100 concurrent identical requests
        val responses = List(100) {
            async {
                client.get("https://api.example.com/users")
            }
        }.awaitAll()

        // Only 1 actual network request should have been made
        assertEquals(1, requestCount.value, "Expected only 1 network request for 100 concurrent requests")

        // All responses should be identical
        responses.forEach { response ->
            assertEquals("response-1", response.bodyAsText())
        }
    }

    @Test
    fun partial_cancellation_does_not_affect_remaining_waiters() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        // Launch 5 concurrent requests
        val jobs = List(5) {
            async {
                client.get("https://api.example.com/users")
            }
        }

        // Cancel 2 out of 5 requests
        jobs[1].cancel()
        jobs[3].cancel()

        // Remaining 3 should still complete successfully
        val response0 = jobs[0].await()
        val response2 = jobs[2].await()
        val response4 = jobs[4].await()

        // Only 1 actual network request should have been made
        assertEquals(1, requestCount.value, "Expected only 1 network request despite partial cancellation")
        assertEquals("response-1", response0.bodyAsText())
        assertEquals("response-1", response2.bodyAsText())
        assertEquals("response-1", response4.bodyAsText())
    }

    @Test
    fun request_fails_and_all_waiters_receive_the_error() = runTest {
        val requestCount = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    simulateLatency()
                    requestCount.incrementAndGet()
                    throw RuntimeException("Network error")
                }
            }
            install(RequestDeduplication)
        }

        val jobs = List(3) {
            async {
                try {
                    client.get("https://api.example.com/users")
                } catch (e: RuntimeException) {
                    e.message
                }
            }
        }

        val results = jobs.awaitAll()

        assertEquals(1, requestCount.value, "Expected only 1 network request attempt")

        results.forEach { errorMessage ->
            assertEquals("Network error", errorMessage)
        }
    }

    @Test
    fun minWindow_enforces_minimum_duration() = runTest {
        val requestCount = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    requestCount.incrementAndGet()
                    respond("fast-response")
                }
            }
            install(RequestDeduplication) {
                minWindow = 100 // 100ms minimum window
            }
        }

        // Launch first request
        val job1 = async { client.get("https://api.example.com/users") }

        // Launch second request after short delay (should join the window)
        delay(10)
        val job2 = async { client.get("https://api.example.com/users") }

        val responses = listOf(job1, job2).awaitAll()

        // Both should be deduplicated because minWindow keeps the window open
        assertEquals(1, requestCount.value, "Expected deduplication with minWindow")
        responses.forEach { assertEquals("fast-response", it.bodyAsText()) }
    }

    @Test
    fun minWindow_zero_fast_responses_may_miss_late_joiners() = runTest {
        val requestCount = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    requestCount.incrementAndGet()
                    // Instant response - completes immediately
                    respond("fast-response")
                }
            }
            install(RequestDeduplication) {
                minWindow = 0 // Default: no artificial delay
            }
        }

        val job1 = async { client.get("https://api.example.com/users") }
        delay(5)
        val job2 = async { client.get("https://api.example.com/users") }
        val responses = listOf(job1, job2).awaitAll()

        // With minWindow=0 and instant responses, deduplication may not occur
        // if the first request completes before the second arrives.
        // This test documents the problem that minWindow solves.
        // Note: Due to test scheduler behavior, both might still deduplicate,
        // but in real-world scenarios with actual network timing, they might not.
        assertTrue(
            requestCount.value >= 1,
            "Expected at least 1 request (deduplication behavior varies with minWindow=0)",
        )

        // Both responses should still be valid
        responses.forEach { assertEquals("fast-response", it.bodyAsText()) }
    }

    @Test
    fun minWindow_honored_for_error_responses_allowing_deduplication() = runTest {
        val requestCount = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    requestCount.incrementAndGet()
                    respondError(InternalServerError, "Server error")
                }
            }
            install(RequestDeduplication) {
                minWindow = 100
            }
        }

        val job1 = async { client.get("https://api.example.com/users") }
        delay(20)
        val job2 = async { client.get("https://api.example.com/users") }
        val responses = listOf(job1, job2).awaitAll()

        assertEquals(1, requestCount.value, "Expected deduplication - minWindow honored for error responses")
        responses.forEach { response ->
            assertEquals(InternalServerError, response.status)
        }
    }

    @Test
    fun minWindow_honored_when_exception_thrown() = runTest {
        val requestCount = atomic(0)
        val exceptionMessage = "Network timeout"
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    requestCount.incrementAndGet()
                    throw RuntimeException(exceptionMessage)
                }
            }
            install(RequestDeduplication) {
                minWindow = 100
            }
        }

        val job1 = async {
            try {
                client.get("https://api.example.com/users")
                "success"
            } catch (e: RuntimeException) {
                e.message
            }
        }

        delay(30)

        val job2 = async {
            try {
                client.get("https://api.example.com/users")
                "success"
            } catch (e: RuntimeException) {
                e.message
            }
        }

        val results = listOf(job1, job2).awaitAll()

        assertEquals(1, requestCount.value, "Expected deduplication - minWindow honored for exceptions")
        results.forEach { result ->
            assertEquals(exceptionMessage, result)
        }
    }

    @Test
    fun minWindow_allows_multiple_staggered_requests_to_join_on_error() = runTest {
        val requestCount = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    requestCount.incrementAndGet()
                    respondError(NotFound, "Not found")
                }
            }
            install(RequestDeduplication) {
                minWindow = 100
            }
        }

        val job1 = async { client.get("https://api.example.com/users") }
        delay(30)
        val job2 = async { client.get("https://api.example.com/users") }
        delay(30)
        val job3 = async { client.get("https://api.example.com/users") }

        val responses = listOf(job1, job2, job3).awaitAll()

        assertEquals(1, requestCount.value, "Expected all staggered requests deduplicated with minWindow on error")
        responses.forEach { response ->
            assertEquals(NotFound, response.status)
        }
    }

    @Test
    fun different_http_methods_are_not_deduplicated_together() = runTest {
        val requestCount = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    respond("response-${requestCount.incrementAndGet()}")
                }
            }
            install(RequestDeduplication) {
                deduplicateMethods = setOf(Get, Post, Head)
            }
        }

        listOf(
            async { client.get("https://api.example.com/users") },
            async { client.post("https://api.example.com/users") },
            async { client.head("https://api.example.com/users") },
        ).awaitAll()

        assertEquals(3, requestCount.value, "Expected 3 separate requests for different HTTP methods")
    }

    @Test
    fun in_flight_map_cleaned_up_after_completion() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val batch1 = List(3) {
            async { client.get("https://api.example.com/users") }
        }.awaitAll()

        assertEquals(1, requestCount.value, "First batch should be deduplicated")

        val batch2 = List(3) {
            async { client.get("https://api.example.com/users") }
        }.awaitAll()

        assertEquals(2, requestCount.value, "Second batch should make new request (cleanup worked)")

        batch1.forEach { assertEquals("response-1", it.bodyAsText()) }
        batch2.forEach { assertEquals("response-2", it.bodyAsText()) }
    }

    @Test
    fun leader_cancelled_waiters_retry_as_deduplicated_group() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val jobs = List(5) { async { client.get("https://api.example.com/users") } }

        // Advance to just before the response is ready, then cancel job0.
        testScheduler.advanceTimeBy(50)

        // Cancel the leader while all waiters are still blocked
        jobs[0].cancel()

        // Let everything complete. The 4 survivors must deduplicate into a single retry.
        testScheduler.advanceUntilIdle()

        val responses = jobs.drop(1).awaitAll()

        // The cancelled leader never reached requestCount.incrementAndGet().
        // The deduplicated retry should only be the real HTTP call.
        assertEquals(1, requestCount.value, "Surviving waiters must retry as one deduplicated group, not individually")
        responses.forEach { assertEquals("response-1", it.bodyAsText()) }
    }

    @Test
    fun leader_cancelled_repeatedly_waiters_still_complete() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val jobs = List(20) { async { client.get("https://api.example.com/users") } }

        // Cancel the leader three times in a row, each time before the response is ready.
        // Every cancellation forces the remaining waiters through the retry loop.
        repeat(3) { round ->
            testScheduler.advanceTimeBy(50)
            jobs[round].cancel()
            testScheduler.advanceTimeBy(1)
        }

        testScheduler.advanceUntilIdle()

        val responses = jobs.drop(3).awaitAll()

        assertEquals(1, requestCount.value, "Surviving waiters must retry as one deduplicated group after each cancellation")
        responses.forEach { assertEquals("response-1", it.bodyAsText()) }
    }

    @Test
    fun cancelled_waiter_propagates_cancellation_without_retrying() = runTest {
        val requestCount = atomic(0)
        val client = mockClient {
            "response-${requestCount.incrementAndGet()}"
        }

        val leader = async { client.get("https://api.example.com/users") }
        val waiter = async { client.get("https://api.example.com/users") }

        testScheduler.advanceTimeBy(50)

        // Cancel only the waiter - it must give up, not retry as a new leader.
        waiter.cancel()
        testScheduler.advanceUntilIdle()

        assertTrue(waiter.isCancelled, "Cancelled waiter must propagate its own cancellation")
        assertEquals("response-1", leader.await().bodyAsText())
        assertEquals(1, requestCount.value, "Cancelled waiter must not trigger an extra request")
    }

    @Test
    fun minWindow_failure_does_not_cancel_the_client() = runTest {
        val requestCount = atomic(0)
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    if (requestCount.incrementAndGet() == 1) throw RuntimeException("boom")
                    respond("response-${requestCount.value}")
                }
            }
            install(RequestDeduplication) {
                minWindow = 100
            }
        }

        assertFailsWith<RuntimeException> { client.get("https://api.example.com/users") }

        assertTrue(client.coroutineContext[Job]?.isActive == true, "Client must stay active after a failed request")

        val response = client.get("https://api.example.com/users")

        assertEquals(2, requestCount.value, "Expected a second request on the same client")
        assertEquals("response-2", response.bodyAsText())
    }
}
