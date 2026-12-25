package io.github.depthbomb.ktor.deprecation

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.coroutines.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant

class DeprecationTest {
    private val since = Instant.parse("2027-01-01T00:00:00Z")
    private val deadline = Instant.parse("2027-07-01T00:00:00Z")

    @Test
    fun retirementBoundaryAndAdvisorySunset() = testApplication {
        var now = since - 1.nanoseconds
        val testClock = object : Clock {
            override fun now(): Instant = now
        }
        var writes = 0
        application {
            routing {
                deprecated(DeprecationPolicy(since) {
                    clock = testClock
                    sunset = deadline
                    retireAtSunset = true
                    successor("/new-writes")
                }) {
                    post("/writes") {
                        writes++
                        call.respondText("saved")
                    }
                }
                deprecated(DeprecationPolicy(since) {
                    clock = testClock
                    sunset = deadline
                }) {
                    get("/advisory") {
                        assertFalse(call.deprecation!!.retireAtSunset)
                        call.respondText("still available")
                    }
                }
            }
        }

        for (instant in listOf(now, since, deadline - 1.nanoseconds, deadline, deadline + 1.nanoseconds)) {
            now = instant
            val response = client.post("/writes")
            assertEquals(if (instant < deadline) HttpStatusCode.OK else HttpStatusCode.Gone, response.status)
            assertEquals(if (instant < deadline) "saved" else "", response.bodyAsText())
            assertEquals(listOf("@1798761600"), response.headers.getAll("Deprecation"))
            assertEquals(listOf("Thu, 01 Jul 2027 00:00:00 GMT"), response.headers.getAll("Sunset"))
            assertEquals(listOf("</new-writes>; rel=\"successor-version\""), response.headers.getAll(HttpHeaders.Link))
            val advisory = client.get("/advisory")
            assertEquals(HttpStatusCode.OK, advisory.status)
            assertEquals("still available", advisory.bodyAsText())
            assertEquals(listOf("@1798761600"), advisory.headers.getAll("Deprecation"))
            assertEquals(listOf("Thu, 01 Jul 2027 00:00:00 GMT"), advisory.headers.getAll("Sunset"))
            assertNull(advisory.headers[HttpHeaders.Link])
        }
        assertEquals(3, writes)
    }

    @Test
    fun resolvedLinksMatchCallMetadata() = testApplication {
        var resolutions = 0
        application {
            routing {
                deprecated(DeprecationPolicy(since) {
                    sunset = deadline
                    migrationGuide("/guide")
                    successor("https://api.example/v2")
                    successor { call ->
                        resolutions++
                        "/v2/${call.pathParameters["id"]!!.encodeURLPathPart()}"
                    }
                    successor { null }
                }) {
                    get("/v1/{id}") {
                        val info = assertNotNull(call.deprecation)
                        assertEquals(since, info.since)
                        assertEquals(deadline, info.sunset)
                        assertEquals("/guide", info.migrationGuide)
                        assertEquals(listOf("https://api.example/v2", "/v2/a%20b"), info.successors)
                        call.response.header(HttpHeaders.Link, "</next>; rel=\"next\"")
                        call.respondText("ok")
                    }
                }
            }
        }
        val response = client.get("/v1/a%20b?id=from-query")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(
            listOf(
                "</guide>; rel=\"deprecation\"",
                "<https://api.example/v2>; rel=\"successor-version\"",
                "</v2/a%20b>; rel=\"successor-version\"",
                "</next>; rel=\"next\"",
            ), response.headers.getAll(HttpHeaders.Link)
        )
        assertEquals(1, resolutions)
    }

    @Test
    fun nearestRouteDefinesTheWholePolicy() = testApplication {
        application {
            routing {
                deprecated(DeprecationPolicy(since) {
                    sunset = deadline
                    successor("/v2")
                }) {
                    route("/v1") {
                        get("/inherited") { call.respondText("ok") }
                        deprecated(DeprecationPolicy(deadline)) {
                            get("/child") { call.respondText("ok") }
                        }
                    }
                }
                deprecated(DeprecationPolicy(since)) {
                    get("/items") { call.respondText("ok") }
                }
                post("/items") {
                    assertNull(call.deprecation)
                    call.respondText("saved")
                }
            }
        }
        val inherited = client.get("/v1/inherited").headers
        assertEquals(listOf("@1798761600"), inherited.getAll("Deprecation"))
        assertEquals(listOf("</v2>; rel=\"successor-version\""), inherited.getAll(HttpHeaders.Link))
        val child = client.get("/v1/child").headers
        assertEquals(listOf("@1814400000"), child.getAll("Deprecation"))
        assertNull(child["Sunset"])
        assertNull(child[HttpHeaders.Link])
        assertEquals("@1798761600", client.get("/items").headers["Deprecation"])
        assertNull(client.post("/items").headers["Deprecation"])
        val missing = client.get("/v1/missing")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertNull(missing.headers["Deprecation"])
    }

    @Test
    fun groupsBindTheirPolicyAtRegistration() = testApplication {
        val original = DeprecationPolicy(since)
        application {
            routing {
                var selected = original
                deprecated(selected) {
                    get("/first") { call.respondText("first") }
                    post("/second") { call.respondText("second") }
                }
                deprecated(original) { get("/third") { call.respondText("third") } }
                selected = DeprecationPolicy(deadline)
                deprecated(selected) { get("/fourth") { call.respondText("fourth") } }
            }
        }

        for (response in listOf(client.get("/first"), client.post("/second"), client.get("/third"))) {
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(listOf("@1798761600"), response.headers.getAll("Deprecation"))
        }
        assertEquals("@1814400000", client.get("/fourth").headers["Deprecation"])
    }

    @Test
    fun authenticationPrecedesRetirement() = testApplication {
        var writes = 0
        application {
            install(Authentication) {
                bearer("token") { authenticate { it.token.takeIf { token -> token == "valid" } } }
            }
            routing {
                authenticate("token") {
                    deprecated(DeprecationPolicy(Instant.fromEpochSeconds(0)) {
                        sunset = Instant.fromEpochSeconds(1)
                        retireAtSunset = true
                        successor { call -> "/new/${call.principal<String>("token")!!}" }
                    }) {
                        post("/protected") {
                            writes++
                            call.respondText("saved")
                        }
                    }
                }
            }
        }
        assertEquals(HttpStatusCode.Unauthorized, client.post("/protected").status)
        val authenticated = client.post("/protected") { bearerAuth("valid") }
        assertEquals(HttpStatusCode.Gone, authenticated.status)
        assertEquals("</new/valid>; rel=\"successor-version\"", authenticated.headers[HttpHeaders.Link])
        assertEquals(0, writes)
    }

    @Test
    fun invalidPoliciesFailDuringSetup() {
        fun rejected(start: Instant = since, configure: DeprecationConfig.() -> Unit = {}) {
            assertFailsWith<IllegalArgumentException> { DeprecationPolicy(start, configure) }
        }
        rejected(since + 1.nanoseconds)
        rejected(Instant.fromEpochSeconds(1_000_000_000_000_000))
        rejected { sunset = Instant.parse("+10000-01-01T00:00:00Z") }
        rejected { sunset = deadline + 1.nanoseconds }
        rejected { sunset = since - 1.nanoseconds }
        rejected { retireAtSunset = true }
        rejected { migrationGuide("/guide>") }
        rejected { successor("/v2/%zz") }
        rejected { successor("/search?tag[]=ktor") }
        rejected { migrationGuide("/docs#part[0]") }
        rejected { successor("urn:example:[x]") }
    }

    @Test
    fun formatsSunsetAtTheFourDigitYearBoundary() = testApplication {
        val expectedSunset = java.time.Instant.parse("9999-12-31T23:59:59Z")
        application {
            routing {
                deprecated(DeprecationPolicy(Instant.parse("0000-01-01T00:00:00Z")) {
                    sunset = Instant.parse("9999-12-31T23:59:59Z")
                }) {
                    get("/") { call.respondText("ok") }
                }
            }
        }

        val response = client.get("/")
        assertEquals("@-62167219200", response.headers["Deprecation"])
        assertEquals(
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(expectedSunset.atZone(java.time.ZoneOffset.UTC)),
            response.headers["Sunset"],
        )
    }

    @Test
    fun fixedLinksKeepEncodedTargetsAndSnapshotTheBuilder() = testApplication {
        val target = "https://[::1]/search?tag%5B%5D=ktor"
        lateinit var builder: DeprecationConfig
        val policy = DeprecationPolicy(since) {
            builder = this
            successor(target)
        }
        builder.successor("/added-later")

        application {
            routing {
                deprecated(policy) {
                    get("/search") { call.respondText(call.deprecation!!.successors.single()) }
                }
            }
        }
        val response = client.get("/search")
        assertEquals(target, response.bodyAsText())
        assertEquals(listOf("<$target>; rel=\"successor-version\""), response.headers.getAll(HttpHeaders.Link))
    }

    @Test
    fun mixedSuccessorsStayOrderedAndIsolatedAcrossCalls() = testApplication {
        application {
            routing {
                deprecated(DeprecationPolicy(since) {
                    successor("/first")
                    successor { call -> call.pathParameters["id"]?.takeUnless { it == "0" }?.let { "/v2/$it" } }
                    successor("/last")
                }) {
                    get("/{id}") { call.respondText(call.deprecation!!.successors.joinToString(",")) }
                }
            }
        }
        startApplication()
        coroutineScope {
            (0..15).map { id ->
                async {
                    val response = client.get("/$id")
                    val expected = if (id == 0) listOf("/first", "/last") else listOf("/first", "/v2/$id", "/last")
                    assertEquals(expected.joinToString(","), response.bodyAsText())
                    assertEquals(
                        expected.map { "<$it>; rel=\"successor-version\"" },
                        response.headers.getAll(HttpHeaders.Link)
                    )
                }
            }.awaitAll()
        }
    }

    @Test
    fun separateBranchesCanRegisterDynamicPoliciesConcurrently() = testApplication {
        val policy = DeprecationPolicy(since) { successor { call -> "/new/${call.pathParameters["id"]}" } }
        application {
            routing {
                val branches = (1..4).map { route("/group-$it") {} }
                runBlocking {
                    branches.map { branch ->
                        async(Dispatchers.Default) {
                            branch.deprecated(policy) {
                                get("/{id}") { call.respondText(call.deprecation!!.successors.single()) }
                            }
                        }
                    }.awaitAll()
                }
            }
        }
        for (id in 1..4) {
            assertEquals("/new/$id", client.get("/group-$id/$id").bodyAsText())
        }
    }

    @Test
    fun invalidResolvedTargetFailsBeforeHandler() = testApplication {
        var called = false
        application {
            routing {
                deprecated(DeprecationPolicy(since) { successor { "/v2\r\nInjected: yes" } }) {
                    get("/") {
                        called = true
                        call.respondText("ok")
                    }
                }
            }
        }
        val response = client.get("/")
        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertNull(response.headers["Deprecation"])
        assertNull(response.headers[HttpHeaders.Link])
        assertFalse(called)
    }
}
