package io.github.depthbomb.ktor.apiversioning

import io.github.depthbomb.ktor.deprecation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.coroutines.*
import kotlin.test.*
import kotlin.time.Instant

private val retiredSince = Instant.parse("2000-01-01T00:00:00Z")
private val retiredSunset = Instant.parse("2001-01-01T00:00:00Z")
private val VERSION_THREE = ApiVersion(3)

private fun retiredPolicy(): DeprecationPolicy = DeprecationPolicy(retiredSince) {
    sunset = retiredSunset
    retireAtSunset = true
    migrationGuide("/migration")
    successor("/replacement")
}

class ApiVersioningRoutingTest {
    @Test
    fun authenticationRunsBeforeRetirementInsideAndOutsideVersioning() = testApplication {
        var handlersRun = 0
        application {
            install(Authentication) {
                bearer("token") {
                    authenticate { credentials ->
                        credentials.token.takeIf { it == "valid" }?.let(::UserIdPrincipal)
                    }
                }
            }
            install(StatusPages) {
                status(HttpStatusCode.Gone) { call, status ->
                    call.respondText("retired response", status = status)
                }
            }
            routing {
                authenticate("token") {
                    versionedApi(VersionSpec(V1, retiredPolicy())) {
                        get("/outside") {
                            handlersRun++
                            call.respondText("handler")
                        }
                    }
                }
                versionedApi(VersionSpec(V2, retiredPolicy()), VersionSpec(VERSION_THREE, retiredPolicy())) {
                    authenticate("token") {
                        get("/inside") {
                            handlersRun++
                            call.respondText("handler")
                        }
                    }
                    authenticate("token", optional = true) {
                        get("/optional") {
                            handlersRun++
                            call.respondText("handler")
                        }
                    }
                }
            }
        }

        for (path in listOf("/api/v1/outside", "/api/v2/inside")) {
            val unauthorized = client.get(path)
            assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
            assertNull(unauthorized.headers["Deprecation"])
            assertNull(unauthorized.headers["Sunset"])
            assertNull(unauthorized.headers[HttpHeaders.Link])

            val authenticated = client.get(path) { bearerAuth("valid") }
            authenticated.assertRetiredWithStatusPage()
        }

        val optionalAnonymous = client.get("/api/v3/optional")
        optionalAnonymous.assertRetiredWithStatusPage()
        val optionalAuthenticated = client.get("/api/v3/optional") { bearerAuth("valid") }
        optionalAuthenticated.assertRetiredWithStatusPage()
        assertEquals(0, handlersRun)
    }

    @Test
    fun unmatchedPathsAndWrongMethodsDoNotRetireOrInvokeHandlers() = testApplication {
        var handlersRun = 0
        application {
            routing {
                versionedApi(VersionSpec(V1, retiredPolicy())) {
                    get("/known") {
                        handlersRun++
                        call.respondText("handler")
                    }
                }
            }
        }

        val unknown = client.get("/api/v1/unknown")
        val wrongMethod = client.post("/api/v1/known")
        assertEquals(HttpStatusCode.NotFound, unknown.status)
        assertEquals(HttpStatusCode.MethodNotAllowed, wrongMethod.status)
        for (response in listOf(unknown, wrongMethod)) {
            assertNull(response.headers["Deprecation"])
            assertNull(response.headers["Sunset"])
            assertNull(response.headers[HttpHeaders.Link])
        }
        assertEquals(0, handlersRun)
    }

    @Test
    fun literalUsersRouteBeatsDeprecatedParameterRouteInEitherRegistrationOrder() = testApplication {
        val policy = DeprecationPolicy(Instant.parse("2099-01-01T00:00:00Z"))
        application {
            routing {
                route("/literal-first") {
                    deprecated(policy) {
                        get("/users/me") { call.respondText("literal") }
                    }
                    get("/users/{id}") { call.respondText("parameter") }
                }
                route("/parameter-first") {
                    deprecated(policy) {
                        get("/users/{id}") { call.respondText("parameter") }
                    }
                    get("/users/me") { call.respondText("literal") }
                }
            }
        }

        val literalFirst = client.get("/literal-first/users/me")
        assertEquals("literal", literalFirst.bodyAsText())
        assertEquals("@${Instant.parse("2099-01-01T00:00:00Z").epochSeconds}", literalFirst.headers["Deprecation"])

        val parameterFirst = client.get("/parameter-first/users/me")
        assertEquals("literal", parameterFirst.bodyAsText())
        assertNull(parameterFirst.headers["Deprecation"])
    }

    @Test
    fun overlappingFromAndBeforeRangesUseTheFirstRegisteredMatchingRoute() = testApplication {
        application {
            routing {
                versionedApi(VersionSpec(V1), VersionSpec(V2)) {
                    before(V2) {
                        get("/overlap") { call.respondText("before") }
                    }
                    from(V1) {
                        get("/overlap") { call.respondText("from") }
                    }
                }
            }
        }

        assertEquals("before", client.get("/api/v1/overlap").bodyAsText())
        assertEquals("from", client.get("/api/v2/overlap").bodyAsText())
    }

    @Test
    fun dynamicSuccessorsStayIsolatedAcrossGroupsConcurrentCallsAndApplications() {
        testApplication {
            application {
                routing {
                    val firstPolicy = DeprecationPolicy(Instant.parse("2099-01-01T00:00:00Z")) {
                        successor { call -> "/first/${call.pathParameters["id"]}" }
                    }
                    val secondPolicy = DeprecationPolicy(Instant.parse("2099-01-01T00:00:00Z")) {
                        successor { call -> "/other/${call.pathParameters["id"]}" }
                    }
                    versionedApi(VersionSpec(V1, firstPolicy), VersionSpec(V2, secondPolicy)) {
                        for (group in listOf("one", "two")) {
                            route("/$group") {
                                get("/{id}") {
                                    call.respondText(call.deprecation!!.successors.single())
                                }
                            }
                        }
                    }
                }
            }
            startApplication()

            coroutineScope {
                (1..20).map { id ->
                    async {
                        val firstVersion = id % 2 == 0
                        val version = if (firstVersion) "v1" else "v2"
                        val group = if (id % 4 < 2) "one" else "two"
                        val response = client.get("/api/$version/$group/$id")
                        val target = if (firstVersion) "/first/$id" else "/other/$id"
                        assertEquals(target, response.bodyAsText())
                        assertEquals(
                            listOf("<$target>; rel=\"successor-version\""),
                            response.headers.getAll(HttpHeaders.Link),
                        )
                    }
                }.awaitAll()
            }
        }

        testApplication {
            application {
                routing {
                    val policy = DeprecationPolicy(Instant.parse("2099-01-01T00:00:00Z")) {
                        successor { call -> "/second/${call.pathParameters["id"]}" }
                    }
                    versionedApi(VersionSpec(V1, policy)) {
                        get("/{id}") {
                            call.respondText(call.deprecation!!.successors.single())
                        }
                    }
                }
            }

            val response = client.get("/api/v1/7")
            assertEquals("/second/7", response.bodyAsText())
            assertEquals(
                listOf("</second/7>; rel=\"successor-version\""),
                response.headers.getAll(HttpHeaders.Link),
            )
        }
    }
}

private suspend fun HttpResponse.assertRetiredWithStatusPage() {
    assertEquals(HttpStatusCode.Gone, status)
    assertEquals("retired response", bodyAsText())
    assertEquals("@${retiredSince.epochSeconds}", headers["Deprecation"])
    assertEquals("Mon, 01 Jan 2001 00:00:00 GMT", headers["Sunset"])
    assertEquals(
        listOf(
            "</migration>; rel=\"deprecation\"",
            "</replacement>; rel=\"successor-version\"",
        ),
        headers.getAll(HttpHeaders.Link),
    )
}