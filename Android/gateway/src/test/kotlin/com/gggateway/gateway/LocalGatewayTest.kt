package com.gggateway.gateway

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalGatewayTest {
    @Test fun uptimeIsClearedWhenServiceStopsAndRecreatedOnRestart() = runBlocking {
        fixture(emptyList()) { service ->
            val firstStart = assertNotNull(service.gateway.runningSince.value)
            service.gateway.start()
            assertEquals(firstStart, service.gateway.runningSince.value)
            service.gateway.stop()
            assertEquals(GatewayPhase.STOPPED, service.gateway.phase.value)
            assertEquals(null, service.gateway.runningSince.value)
            service.gateway.start()
            assertEquals(GatewayPhase.RUNNING, service.gateway.phase.value)
            assertTrue(assertNotNull(service.gateway.runningSince.value) >= firstStart)
        }
    }

    @Test fun openAiAndGeminiShareHttpAndCaptureTheRealResponse() = runBlocking {
        val profiles = listOf(Account(label = "fixture", signedIn = true))
        fixture(profiles) { service ->
            val openAi = service.request("/v1/chat/completions", """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":true}""")
            assertEquals(200, openAi.statusCode())
            assertContains(openAi.body(), "fixture output")
            assertContains(openAi.body(), "[DONE]")
            assertEquals(1, Regex("\"choices\":\\[\\]").findAll(openAi.body()).count())

            val native = service.request("/v1beta/models/pg-gemini-4-neon:streamGenerateContent", """{"contents":[{"parts":[{"text":"hi"}]}]}""")
            assertEquals(200, native.statusCode())
            assertTrue(native.body().startsWith("["))
            assertContains(native.body(), "fixture output")
            assertContains(native.body(), "usageMetadata")

            val geminiSync = service.request("/v1beta/models/pg-gemini-4-neon:generateContent?alt=sse", """{"contents":[{"parts":[{"text":"hi"}]}]}""")
            assertEquals("fixture output", parseJson(geminiSync.body())["candidates"].at(0)["content"]["parts"].at(0)["text"].text)
            assertTrue(service.upstreamRequests.get() >= 3)
            withTimeout(5000) { service.invocations.revision.first { it >= 3L } }
            assertTrue(service.captures.summaries.value.any { it.clientPath.contains("streamGenerateContent") })
            val records = service.invocations.query(0)
            val nativeRecord = records.single { it.protocol == ApiProtocol.GEMINI && it.stream }
            assertEquals(native.body(), service.captures.detail(assertNotNull(nativeRecord.captureId))?.clientRawResponse)
            assertEquals("no", openAi.headers().firstValue("X-Accel-Buffering").orElse(""))
            assertEquals("stop", records.single { it.protocol == ApiProtocol.OPENAI }.clientFinishReason)
            val syncRecord = records.single { it.protocol == ApiProtocol.GEMINI && !it.stream }
            assertEquals("STOP", syncRecord.clientFinishReason)
            assertNotNull(syncRecord.ttftMs)
        }
    }

    @Test fun localKeyAndCrossOriginRulesProtectLocalEndpoints() = runBlocking {
        fixture(emptyList()) { service ->
            val lists = service.request("/v1beta/models")
            assertEquals(200, lists.statusCode())
            assertContains(lists.body(), "models/pg-gemini-4-neon")
            assertEquals(200, service.request("/v1/models").statusCode())
            assertTrue(service.captures.summaries.value.none { it.clientPath.endsWith("/models") })
            assertEquals(200, service.request("/v1beta/models", bearer = "placeholder").statusCode())
            assertEquals(401, service.request("/v1/models", key = null, origin = "https://example.com").statusCode())
            assertEquals(200, service.request("/v1/models", origin = "https://example.com").statusCode())
            assertEquals(401, service.request("/health", key = null).statusCode())
            assertEquals(404, service.request("/health").statusCode())
            assertEquals(404, service.request("/").statusCode())
            assertEquals(204, service.request("/v1/models", method = "OPTIONS", origin = "http://127.0.0.1:${service.port}").statusCode())
            assertEquals(204, service.request("/v1/models", method = "OPTIONS", origin = "https://example.com").statusCode())
            val missing = service.request("/v1/chat/completions", key = null)
            assertEquals(401, missing.statusCode())
            assertContains(missing.body(), "authentication_error")
            assertEquals(401, service.request("/__debug/logs", key = null).statusCode())
            assertEquals(404, service.request("/__debug/logs").statusCode())
            assertEquals(404, service.request("/__debug/captures").statusCode())
            assertEquals(403, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port}"))
        }
    }

    @Test fun lanAccessAllowsPrivateLanHostsAndStillBlocksPublicDomains() = runBlocking {
        assertTrue(isPrivateLanIPv4("192.168.1.23"))
        assertTrue(isPrivateLanIPv4("10.0.0.5"))
        assertTrue(isPrivateLanIPv4("172.20.10.1"))
        assertTrue(isPrivateLanIPv4("169.254.1.2"))
        assertTrue(isPrivateLanIPv4("100.64.1.2"))
        assertTrue(!isPrivateLanIPv4("8.8.8.8"))
        assertTrue(!isPrivateLanIPv4("172.32.0.1"))
        assertTrue(!isPrivateLanIPv4("100.128.0.1"))
        assertTrue(!isPrivateLanIPv4("010.0.0.1"))
        assertTrue(!isPrivateLanIPv4("evil.test"))

        fixture(emptyList(), settings = { it.copy(allowLan = true, ipv6Loopback = true) }) { service ->
            assertEquals(200, service.request("/v1/models").statusCode())
            assertEquals(200, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port}"))
            assertEquals(200, service.requestStatusWithHost("/v1/models", "172.20.10.1:${service.port}"))
            assertEquals(200, service.requestStatusWithHost("/v1/models", "[::1]:${service.port}", connectHost = "::1"))
            assertEquals(401, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port}", includeKey = false))
            assertEquals(403, service.requestStatusWithHost("/v1/models", "evil.test:${service.port}"))
            assertEquals(403, service.requestStatusWithHost("/v1/models", "8.8.8.8:${service.port}"))
            assertEquals(403, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port + 1}"))
        }

        fixture(emptyList(), settings = { it.copy(allowLan = true, ipv6Loopback = false) }) { service ->
            assertEquals(200, service.request("/v1/models").statusCode())
            assertEquals(200, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port}"))
            assertEquals(403, service.requestStatusWithHost("/v1/models", "[::1]:${service.port}"))
            val ipv6ByLiteral = runCatching { service.requestStatusWithHost("/v1/models", "[::1]:${service.port}", connectHost = "::1") }.getOrNull()
            assertTrue(ipv6ByLiteral == null || ipv6ByLiteral == 403)
            val ipv6ByLocalhost = runCatching { service.requestStatusWithHost("/v1/models", "localhost:${service.port}", connectHost = "::1") }.getOrNull()
            assertTrue(ipv6ByLocalhost == null || ipv6ByLocalhost == 403)
        }
    }

    @Test fun occupiedLanPortFailsStartupWithoutAnUncaughtException() = runBlocking {
        fixture(emptyList(), settings = { it.copy(allowLan = true) }) { service ->
            service.gateway.stop()
            val uncaught = AtomicReference<Throwable>()
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught.compareAndSet(null, error) }
            try {
                val conflictPort = ServerSocket().use { occupied ->
                    occupied.bind(InetSocketAddress("127.0.0.1", 0))
                    val bound = occupied.localPort
                    service.state.update { it.copy(config = it.config.copy(port = bound)) }
                    assertFailsWith<BindException> { service.gateway.start() }
                    bound
                }
                assertNull(uncaught.get())
                assertEquals(GatewayPhase.STOPPED, service.gateway.phase.value)
                assertNull(service.gateway.boundPort)
                service.gateway.start()
                assertEquals(conflictPort, service.gateway.boundPort)
                assertEquals(200, service.request("/v1/models").statusCode())
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
            assertNull(uncaught.get())
        }
    }

    @Test fun capturePreviewTruncatesWhileDetailPreservesFullLargeClientBody() = runBlocking {
        fixture(listOf(Account(label = "fixture", signedIn = true))) { service ->
            val image = "abcd".repeat(300_000)
            val body = """{"contents":[{"parts":[{"text":"图🙂\nneeds \"escaping\""},{"inlineData":{"mimeType":"image/png","data":"$image"}}]}]}"""
            val result = service.request("/v1beta/models/pg-gemini-4-neon:generateContent", body)
            assertEquals(200, result.statusCode())
            withTimeout(5000) { service.invocations.revision.first { it >= 1L } }
            val id = assertNotNull(service.invocations.query(0).single().captureId)
            val preview = assertNotNull(service.captures.preview(id))
            assertTrue(preview.clientRequestTruncated)
            assertEquals(body.take(24_000), preview.traffic.clientRequestBody)
            val detail = assertNotNull(service.captures.detail(id))
            assertEquals(id, detail.summary.id)
            assertEquals(body, detail.clientRequestBody)
        }
    }

    @Test fun rejectsUnsupportedExpectAndAmbiguousFramingBeforeReadingBody() = runBlocking {
        fixture(emptyList()) { service ->
            val path = "/v1/chat/completions"
            assertEquals(417, service.requestStatus(path, listOf("Expect: fixture", "Content-Length: 12")))
            assertEquals(400, service.requestStatus(path, listOf("Content-Length: -1")))
            assertEquals(400, service.requestStatus(path, listOf("Content-Length: 1", "Content-Length: 1")))
            assertEquals(400, service.requestStatus(path, listOf("Transfer-Encoding: chunked", "Content-Length: 0"), "0\r\n\r\n"))
            assertEquals(400, service.requestStatus(path, listOf("Transfer-Encoding: chunked", "Transfer-Encoding: chunked"), "0\r\n\r\n"))
            assertEquals(431, service.requestStatus(path, List(11) { "X-Fixture-$it: ${"a".repeat(6500)}" }))
            assertEquals(0, service.upstreamRequests.get())
        }
    }

    @Test fun changingApiKeyImmediatelyRejectsPreviousKey() = runBlocking {
        fixture(emptyList()) { service ->
            assertEquals(200, service.request("/v1beta/models").statusCode())
            service.state.update { it.copy(config = it.config.copy(apiKey = LocalApiKey.generate())) }
            assertEquals(401, service.request("/v1beta/models").statusCode())
        }
    }

    @Test fun malformedNativeRequestKeepsDeliveryAndEmptyGroundingDoesNotCommitSuccess() = runBlocking {
        val frames = batch(wire(0 to wireList(wire(7 to wireList()))))
        fixture(listOf(Account(signedIn = true, label = "fixture")), generationReply = { 200 to frames }) { service ->
            val path = "/v1beta/models/pg-gemini-4-neon:streamGenerateContent?alt=sse"
            assertEquals(400, service.request(path, "{").statusCode())
            assertEquals(502, service.request(path, """{"contents":[{"parts":[{"text":"hi"}]}]}""").statusCode())
            withTimeout(5_000) { service.invocations.revision.first { it >= 2 } }
            val records = service.invocations.query(0)
            assertTrue(records.all { it.delivery == Delivery.SSE.label })
            assertEquals("INVALID_ARGUMENT", records.single { it.httpStatus == 400 }.errorStatus)
            assertEquals("UNAVAILABLE", records.single { it.httpStatus == 502 }.errorStatus)
        }
    }

    @Test fun retryBudgetIsSharedAcrossAccounts() = runBlocking {
        val accounts = listOf(Account(signedIn = true, label = "a"), Account(signedIn = true, label = "b"))
        fixture(accounts, settings = { it.copy(autoRetry = true, retryCount = 1, retryIntervalMs = 0) },
            generationReply = { 429 to """{"error":{"message":"Request limit per minute"}}""" }) { service ->
            assertEquals(429, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(3, service.upstreamRequests.get())
            withTimeout(5_000) { service.invocations.revision.first { it > 0 } }
            assertEquals(1, service.invocations.query(0).single().retryCount)
        }
    }

    @Test fun authorization403MarksReloginAfterRefreshAndRegionPauseStays403() = runBlocking {
        val account = Account(signedIn = true, label = "fixture")
        fixture(listOf(account), generationReply = { 403 to """{"error":{"message":"The caller does not have permission"}}""" }) { service ->
            assertEquals(403, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(2, service.upstreamRequests.get())
            assertTrue(service.state.account(account.id)?.loginRequired == true)
        }
        fixture(listOf(account), generationReply = { 400 to """{"error":{"message":"User location is not supported for the API use."}}""" }) { service ->
            assertEquals(403, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(403, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(1, service.upstreamRequests.get())
        }
    }

    @Test fun lowTierCooldownDoesNotMaskTierRequirement() = runBlocking {
        val account = Account(signedIn = true, label = "fixture")
        fixture(listOf(account)) { service ->
            service.state.updateAccount(account.id) {
                it.copy(models = null, cooldowns = mapOf("" to Cooldown(System.currentTimeMillis() + 60_000)))
            }
            val reply = service.request("/v1/chat/completions", chat.replace("neon", "carbon"))
            assertEquals(403, reply.statusCode())
            assertContains(reply.body(), "Ultra")
            assertEquals(0, service.upstreamRequests.get())
        }
    }

    @Test fun disablingActiveAccountSwitchesWithoutChargingItAFailure() = runBlocking {
        val first = Account(label = "first", signedIn = true)
        val second = Account(label = "second", signedIn = true)
        val upstreamStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        fixture(listOf(first, second), generationReply = { cookie ->
            if (cookie.contains("fixture-first")) {
                upstreamStarted.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
                502 to "Fixture first account ended"
            } else 200 to batch(frame("second account", 1))
        }) { service ->
            val pending = async(Dispatchers.IO) { service.request("/v1/chat/completions", chat) }
            try {
                withTimeout(5_000) { upstreamStarted.await() }
                service.state.updateAccount(first.id) { it.copy(enabled = false) }
                service.gateway.upstream.cancelAccount(first.id)
            } finally {
                release.countDown()
            }
            val reply = pending.await()
            assertEquals(200, reply.statusCode())
            assertContains(reply.body(), "second account")
            assertEquals(0, service.state.account(first.id)?.failures)
            assertEquals(1, service.state.account(second.id)?.successes)
        }
    }

    @Test fun editingAccountIsSkippedAndNonStreamHoldsPowerDuringSigning() = runBlocking {
        val editing = Account(label = "editing", signedIn = true)
        val usable = Account(label = "usable", signedIn = true)
        val leases = AtomicInteger()
        fixture(listOf(editing, usable),
            isEditing = { it == editing.id },
            power = StreamPower {
                leases.incrementAndGet()
                AutoCloseable { leases.decrementAndGet() }
            },
            beforeSign = { assertEquals(1, leases.get()) }) { service ->
            assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
            withTimeout(5_000) { service.invocations.revision.first { it > 0 } }
            assertEquals(0, leases.get())
            assertEquals(1, service.upstreamRequests.get())
            assertEquals(0, service.state.account(editing.id)?.successes)
            assertEquals(1, service.state.account(usable.id)?.successes)
        }
    }

    @Test fun accountSwitchAndContinuationKeepOneOpenAiCompletion() = runBlocking {
        val profiles = listOf(Account(label = "limited", signedIn = true), Account(label = "ok", signedIn = true))
        fixture(profiles, continueGeneration = true) { service ->
            val content = """{"model":"pg-gemini-4-neon","max_tokens":70000,"messages":[{"role":"user","content":"hi"}],"stream":true}"""
            val response = service.request("/v1/chat/completions", content)
            assertEquals(200, response.statusCode())
            assertContains(response.body(), "first round")
            assertContains(response.body(), "second round")
            assertEquals(1, Regex("\"finish_reason\":\"stop\"").findAll(response.body()).count())
            assertEquals(1, Regex("\"choices\":\\[\\]").findAll(response.body()).count())
            assertEquals(3, service.upstreamRequests.get())
            withTimeout(5000) { service.invocations.revision.first { it > 0L } }
            val record = service.invocations.query(0).first { it.status == InvocationStatus.SUCCESS }
            assertEquals("ok", record.accountLabel)
            assertEquals(1, record.continued)
            assertEquals(1, record.switchCount)
            val capture = service.captures.detail(record.captureId!!)
            assertEquals(listOf(1, 2), capture?.upstreamRounds?.map { it.number })
            assertContains(capture!!.upstreamRounds.first().rawResponse, "first round")
        }
    }

    @Test fun stoppingServiceFinishesStreamingProducerBeforePublishing503() = runBlocking {
        val signing = CompletableDeferred<Unit>()
        val producerStopped = CompletableDeferred<Unit>()
        fixture(listOf(Account(label = "fixture", signedIn = true)), beforeSign = {
            signing.complete(Unit)
            try { awaitCancellation() } finally { producerStopped.complete(Unit) }
        }) { service ->
            Socket("127.0.0.1", service.port).use { peer ->
                service.sendChat(peer, stream = true)
                withTimeout(5_000) { signing.await() }
                service.gateway.stop()
                val records = withTimeout(5_000) {
                    service.invocations.visible.first { it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE } }
                }
                assertTrue(producerStopped.isCompleted)
                val record = records.values.single()
                assertEquals(503, record.httpStatus)
                assertEquals(InvocationStatus.ERROR, record.status)
            }
        }
    }

    @Test fun streamDeliversFullTextWhenCaptureIsTruncated() = runBlocking {
        val output = "中文🙂".repeat(85_000)
        fixture(listOf(Account(label = "fixture", signedIn = true)), generationOutput = output) { service ->
            val reply = service.request("/v1/chat/completions",
                """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":true}""")
            assertEquals(200, reply.statusCode())
            assertContains(reply.body(), output)
            withTimeout(5_000) { service.invocations.revision.first { it > 0 } }
            val id = service.invocations.visible.value.values.single().captureId!!
            val capture = service.captures.detail(id)!!
            assertTrue(capture.clientRawResponse.endsWith(TRUNCATION))
            assertTrue(capture.clientRawResponse.toByteArray().size <= CAPTURE_FIELD_LIMIT)
            assertTrue(capture.clientChunks.all { it.toByteArray().size <= CAPTURE_CHUNK_LIMIT })
        }
    }

    @Test fun nonStreamingPeerDisconnectIsRecordedAs499() = runBlocking {
        fixture(listOf(Account(label = "fixture", signedIn = true)), generationOutput = "a".repeat(8 * 1024 * 1024)) { service ->
            Socket().use { peer ->
                peer.receiveBufferSize = 4096
                peer.soTimeout = 5_000
                peer.connect(InetSocketAddress("127.0.0.1", service.port))
                service.sendChat(peer, stream = false)
                // Wait for an actual response and then close while the body is still being written.
                assertContains(peer.getInputStream().bufferedReader().readLine(), " 200 ")
                assertEquals(InvocationStatus.ACTIVE, service.invocations.visible.value.values.single().status)
                peer.setSoLinger(true, 0)
            }
            val records = withTimeout(5_000) {
                service.invocations.visible.first { it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE } }
            }
            val record = records.values.single()
            assertEquals(499, record.httpStatus, record.error)
            assertEquals(InvocationStatus.CANCELLED, record.status)
        }
    }

    private class Fixture(val key: String, val upstreamRequests: AtomicInteger, val invocations: InvocationStore,
        val captures: RawTrafficStore, val gateway: LocalGateway, val state: GatewayState) {
        val port: Int get() = state.snapshot.config.port
        val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
        fun sendChat(peer: Socket, stream: Boolean) {
            val body = """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":$stream}"""
            val request = listOf("POST /v1/chat/completions HTTP/1.1", "Host: 127.0.0.1:$port", "X-API-Key: $key",
                "Content-Type: application/json", "Content-Length: ${body.length}", "Connection: close", "", body).joinToString("\r\n")
            peer.getOutputStream().write(request.toByteArray())
            peer.getOutputStream().flush()
        }

        fun request(path: String, json: String? = null, key: String? = this.key, origin: String? = null,
            bearer: String? = null, method: String = "GET"): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
            key?.let { builder.header("x-api-key", it) }
            origin?.let { builder.header("Origin", it) }
            bearer?.let { builder.header("Authorization", "Bearer $it") }
            if (json != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json))
            else if (method != "GET") builder.method(method, HttpRequest.BodyPublishers.noBody())
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }

        fun sendRaw(peer: Socket, method: String, path: String, headers: List<String>, body: String = "") {
            val request = (listOf("$method $path HTTP/1.1", "Host: 127.0.0.1:$port", "X-API-Key: $key") +
                headers + listOf("", body)).joinToString("\r\n")
            peer.getOutputStream().write(request.toByteArray())
            peer.getOutputStream().flush()
        }

        fun requestStatus(path: String, headers: List<String>, body: String = "") = Socket("127.0.0.1", port).use { peer ->
            peer.soTimeout = 5_000
            sendRaw(peer, "POST", path, headers + "Connection: close", body)
            peer.getInputStream().bufferedReader().readLine()?.split(' ')?.getOrNull(1)?.toIntOrNull()
        }

        fun requestStatusWithHost(
            path: String,
            hostHeader: String,
            includeKey: Boolean = true,
            connectHost: String = "127.0.0.1",
        ) = Socket(connectHost, port).use { peer ->
            peer.soTimeout = 5_000
            val lines = buildList {
                add("GET $path HTTP/1.1")
                add("Host: $hostHeader")
                if (includeKey) add("X-API-Key: $key")
                add("Connection: close")
                add("")
                add("")
            }
            peer.getOutputStream().write(lines.joinToString("\r\n").toByteArray())
            peer.getOutputStream().flush()
            peer.getInputStream().bufferedReader().readLine()?.split(' ')?.getOrNull(1)?.toIntOrNull()
        }
    }

    private suspend fun fixture(accounts: List<Account>, continueGeneration: Boolean = false, generationOutput: String = "fixture output",
        beforeSign: suspend () -> Unit = {}, settings: (GatewayConfig) -> GatewayConfig = { it },
        isEditing: (String) -> Boolean = { false }, power: StreamPower = StreamPower { AutoCloseable {} },
        generationReply: ((String) -> Pair<Int, String>)? = null, test: suspend (Fixture) -> Unit) {
        val root = Files.createTempDirectory("android-gateway-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val port = ServerSocket(0).use { it.localPort }
        val remote = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = AtomicInteger()
        remote.createContext("/") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            val (code, response) = when (exchange.requestURI.path) {
                "/GetAiStudioBenefitTier" -> 200 to "[0]"
                "/ListModels" -> 200 to wireList(wireList(wire(0 to value("models/gemini-4-neon"), 3 to value("Neon"), 6 to value(65_536),
                    7 to wireList(value("generateContent")), 64 to wireList(value(1), value(91)), 85 to value(1_048_576)))).toString()
                else -> {
                    calls.incrementAndGet()
                    generationReply?.invoke(exchange.requestHeaders.getFirst("Cookie").orEmpty()) ?: when {
                        exchange.requestHeaders.getFirst("Cookie")?.contains("limited") == true ->
                            429 to """{"error":{"message":"You've reached your usage limit for this model (resets in 10 hours)."}}"""
                        continueGeneration && parseJson(request).at(16).text == null ->
                            200 to batch(frame("first round", 22, Usage(13, 3, 2, 1, 0, 17)), frame(null, null, checkpoint = "fixture-checkpoint"))
                        continueGeneration -> 200 to batch(frame("second round", 1, Usage(18, 4, 3, 1, 0, 23)))
                        else -> 200 to batch(frame(generationOutput, 1, Usage(13, 4, 2, 1, 0, 18)))
                    }
                }
            }
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        remote.start()
        val config = settings(GatewayConfig(port = port, ipv6Loopback = false, saveCaptures = true))
        val state = GatewayState(GatewayPreferences(config, accounts)) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val signer = object : AccountSigner {
            override fun isEditing(accountId: String): Boolean = isEditing.invoke(accountId)
            override suspend fun material(account: Account) = SessionMaterial("SAPISID=fixture-${account.label}", "", 0, "FixtureBrowser/1.0", "fixture-key")
            override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String): SignedRequest {
                beforeSign()
                return SignedRequest("!fixture-proof", material(account))
            }
            override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) = Unit
        }
        val upstream = PlaygroundClient(state, signer, logs, captures, "http://127.0.0.1:${remote.address.port}")
        val gateway = LocalGateway(state, upstream, invocations, logs, captures, power)
        try {
            var started = false
            var attempt = 0
            while (!started) {
                try {
                    gateway.start()
                    started = true
                } catch (error: BindException) {
                    if (++attempt >= 5) throw error
                    val nextPort = ServerSocket(0).use { it.localPort }
                    state.update { it.copy(config = it.config.copy(port = nextPort)) }
                }
            }
            test(Fixture(config.apiKey, calls, invocations, captures, gateway, state))
        } finally {
            gateway.stop()
            remote.stop(0)
            scope.cancel()
            root.deleteRecursively()
        }
    }

    private val chat = """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}]}"""
}
