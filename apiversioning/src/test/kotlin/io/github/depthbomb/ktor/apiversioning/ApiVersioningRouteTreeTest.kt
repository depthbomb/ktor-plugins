package io.github.depthbomb.ktor.apiversioning

import io.github.depthbomb.ktor.deprecation.DeprecationPolicy
import io.github.depthbomb.ktor.deprecation.deprecated
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlin.test.*
import kotlin.time.Instant

class ApiVersioningRouteTreeTest {
    @Test
    fun fromAndBeforeOutsideVersionedApiFailDuringSetup() {
        assertFailsWith<IllegalStateException> {
            testApplication {
                application {
                    routing {
                        from(V1) {}
                    }
                }
                client.get("/")
            }
        }

        assertFailsWith<IllegalStateException> {
            testApplication {
                application {
                    routing {
                        before(V2) {}
                    }
                }
                client.get("/")
            }
        }
    }

    @Test
    fun matchingManualRouteDeclaredBeforeVersionedApiHasNoVersion() {
        assertFailsWith<IllegalStateException> {
            testApplication {
                application {
                    routing {
                        route("/api/v1") {
                            from(V1) { get("/manual") { call.respondText("manual") } }
                        }
                        versionedApi(VersionSpec(V1)) {
                            get("/versioned") { call.respondText("versioned") }
                        }
                    }
                }
                client.get("/api/v1/manual")
            }
        }
    }

    @Test
    fun matchingManualRouteDeclaredAfterVersionedApiHasNoVersion() {
        assertFailsWith<IllegalStateException> {
            testApplication {
                application {
                    routing {
                        versionedApi(VersionSpec(V1)) {
                            get("/versioned") { call.respondText("versioned") }
                        }
                        route("/api/v1") {
                            from(V1) { get("/manual") { call.respondText("manual") } }
                        }
                    }
                }
                client.get("/api/v1/manual")
            }
        }
    }

    @Test
    fun repeatedVersionedApiCallsKeepTheirVersionScopesSeparate() = testApplication {
        application {
            routing {
                versionedApi(VersionSpec(V1)) {
                    get("/first") { call.respondText("first") }
                }
                versionedApi(VersionSpec(V1)) {
                    get("/second") { call.respondText("second") }
                }
                versionedApi(VersionSpec(V2)) {
                    from(V2) { get("/third") { call.respondText("third") } }
                }
            }
        }

        assertEquals("first", client.get("/api/v1/first").bodyAsText())
        assertEquals("second", client.get("/api/v1/second").bodyAsText())
        assertEquals("third", client.get("/api/v2/third").bodyAsText())
    }

    @Test
    fun nearestNestedVersionWins() = testApplication {
        application {
            routing {
                versionedApi(VersionSpec(V1)) {
                    get("/outer") { call.respondText("outer") }
                    versionedApi(VersionSpec(V3)) {
                        from(V2) { get("/nested") { call.respondText("nested") } }
                        before(V3) { get("/excluded") { call.respondText("excluded") } }
                    }
                }
            }
        }

        assertEquals("outer", client.get("/api/v1/outer").bodyAsText())
        assertEquals("nested", client.get("/api/v1/api/v3/nested").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/api/v3/excluded").status)
    }

    @Test
    fun separateApplicationsUseOnlyTheirOwnVersionLists() {
        testApplication {
            application {
                routing {
                    versionedApi(VersionSpec(V1)) {
                        get("/only-v1") { call.respondText("v1 app") }
                    }
                }
            }

            assertEquals("v1 app", client.get("/api/v1/only-v1").bodyAsText())
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v3/only-v1").status)
        }

        testApplication {
            application {
                routing {
                    versionedApi(VersionSpec(V3)) {
                        get("/only-v3") { call.respondText("v3 app") }
                    }
                }
            }

            assertEquals("v3 app", client.get("/api/v3/only-v3").bodyAsText())
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/only-v3").status)
        }
    }

    @Test
    fun literalRoutesBeatParameterRoutesInEitherRegistrationOrder() = testApplication {
        application {
            routing {
                versionedApi(VersionSpec(V1)) {
                    route("/literal-first") {
                        from(V1) {
                            get("/users/{id}") { call.respondText("parameter") }
                            get("/users/me") { call.respondText("literal") }
                        }
                    }
                    route("/parameter-first") {
                        from(V1) {
                            get("/users/me") { call.respondText("literal") }
                            get("/users/{id}") { call.respondText("parameter") }
                        }
                    }
                }
            }
        }

        for (prefix in listOf("literal-first", "parameter-first")) {
            assertEquals("literal", client.get("/api/v1/$prefix/users/me").bodyAsText())
            assertEquals("parameter", client.get("/api/v1/$prefix/users/42").bodyAsText())
        }
    }

    @Test
    fun capturedRouteCannotRegisterVersionedRoutesAfterSetupOrFromAHandler() = testApplication {
        lateinit var capturedRoute: Route
        var handlerFailure: Throwable? = null
        application {
            routing {
                versionedApi(VersionSpec(V1)) {
                    capturedRoute = this
                    get("/trigger") {
                        handlerFailure = runCatching {
                            capturedRoute.from(V1) {
                                get("/from-handler") { call.respondText("late") }
                            }
                        }.exceptionOrNull()
                        call.respondText("trigger")
                    }
                }
            }
        }
        startApplication()

        assertEquals("trigger", client.get("/api/v1/trigger").bodyAsText())
        assertTrue(handlerFailure is IllegalStateException, "from() in a handler should fail during route setup")
        assertFailsWith<IllegalStateException> {
            capturedRoute.before(V2) { get("/after-setup") { call.respondText("late") } }
        }
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/from-handler").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/after-setup").status)
    }

    @Test
    fun lookupWorksThroughRoutesAuthenticationAndDeprecationInEitherNestingOrder() = testApplication {
        val policy = DeprecationPolicy(Instant.parse("2099-01-01T00:00:00Z"))
        application {
            install(Authentication) {
                bearer("optional") { authenticate { credentials -> UserIdPrincipal(credentials.token) } }
            }
            routing {
                authenticate("optional", optional = true) {
                    versionedApi(VersionSpec(V1), VersionSpec(V2), VersionSpec(V3)) {
                        route("/auth-ancestor") {
                            from(V2) { get { call.respondText("auth ancestor") } }
                        }
                    }
                }
                versionedApi(VersionSpec(V1), VersionSpec(V2), VersionSpec(V3)) {
                    authenticate("optional", optional = true) {
                        route("/auth-descendant") {
                            before(V3) { get { call.respondText("auth descendant") } }
                        }
                    }
                    deprecated(policy) {
                        route("/deprecation-descendant") {
                            from(V2) { get { call.respondText("deprecation descendant") } }
                        }
                    }
                }
                deprecated(policy) {
                    versionedApi(VersionSpec(V1), VersionSpec(V2), VersionSpec(V3)) {
                        route("/deprecation-ancestor") {
                            before(V2) { get { call.respondText("deprecation ancestor") } }
                        }
                    }
                }
            }
        }

        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/auth-ancestor").status)
        for (version in listOf(V2, V3)) {
            assertEquals("auth ancestor", client.get("/api/${version.segment}/auth-ancestor").bodyAsText())
        }

        for (version in listOf(V1, V2)) {
            assertEquals("auth descendant", client.get("/api/${version.segment}/auth-descendant").bodyAsText())
        }
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v3/auth-descendant").status)

        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/deprecation-descendant").status)
        for (version in listOf(V2, V3)) {
            val response = client.get("/api/${version.segment}/deprecation-descendant")
            assertEquals("deprecation descendant", response.bodyAsText())
            assertEquals("@${policy.since.epochSeconds}", response.headers["Deprecation"])
        }

        val deprecatedAncestor = client.get("/api/v1/deprecation-ancestor")
        assertEquals("deprecation ancestor", deprecatedAncestor.bodyAsText())
        assertEquals("@${policy.since.epochSeconds}", deprecatedAncestor.headers["Deprecation"])
        for (version in listOf(V2, V3)) {
            assertEquals(HttpStatusCode.NotFound, client.get("/api/${version.segment}/deprecation-ancestor").status)
        }
    }
}