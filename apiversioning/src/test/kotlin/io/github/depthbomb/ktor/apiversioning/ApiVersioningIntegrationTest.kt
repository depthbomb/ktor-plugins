package io.github.depthbomb.ktor.apiversioning

import io.github.depthbomb.ktor.deprecation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.resources.*
import io.ktor.server.application.*
import io.ktor.server.resources.*
import io.ktor.server.resources.Resources
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlin.test.*
import kotlin.time.Instant

private val VERSION_3 = ApiVersion(3)
private val futureSince = Instant.parse("2099-01-01T00:00:00Z")
private val futureSunset = Instant.parse("2099-07-01T00:00:00Z")

@Resource("/people/{name}")
private class VersioningPerson(val name: String, val view: String)

@Resource("/unsafe/{value}")
private class UnsafeValue(val value: String)

context(_: ApiVersion)
fun Route.versioningIntegrationRoutes() {
    get("/plain") {
        call.respondText(if (call.deprecation == null) "plain:unmarked" else "plain:deprecated")
    }
    before(V2) {
        get("/before-v2") { call.respondText("before-v2") }
    }
    from(V2) {
        get("/from-v2") { call.respondText("from-v2") }
    }
    get<VersioningPerson> { person -> call.respondText("${person.name}: ${person.view}") }
    get("/links/{id}") {
        val info = assertNotNull(call.deprecation)
        call.respondText(
            listOf(
                info.since.epochSeconds.toString(),
                info.sunset.toString(),
                info.migrationGuide.toString(),
                *info.successors.toTypedArray(),
            ).joinToString("\n")
        )
    }
}

class ApiVersioningIntegrationTest {
    @Test
    fun plainResourceAndSeparateExtensionRoutesUseVersionPoliciesAndRanges() = testApplication {
        application {
            install(Resources)
            routing {
                val policy = DeprecationPolicy(futureSince) { sunset = futureSunset }
                versionedApi(VersionSpec(V1, policy), VersionSpec(V2), VersionSpec(VERSION_3)) {
                    versioningIntegrationRoutes()
                }
            }
        }

        assertEquals("plain:deprecated", client.get("/api/v1/plain").bodyAsText())
        assertEquals("@${futureSince.epochSeconds}", client.get("/api/v1/plain").headers["Deprecation"])

        for (version in listOf(V2, VERSION_3)) {
            val response = client.get("/api/${version.segment}/plain")
            assertEquals("plain:unmarked", response.bodyAsText())
            assertNull(response.headers["Deprecation"])
            assertNull(response.headers["Sunset"])
            assertNull(response.headers[HttpHeaders.Link])
        }

        assertEquals("Maeve: full", client.get("/api/v1/people/Maeve?view=full").bodyAsText())
        assertEquals("before-v2", client.get("/api/v1/before-v2").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v2/before-v2").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/from-v2").status)
        assertEquals("from-v2", client.get("/api/v2/from-v2").bodyAsText())
        assertEquals("from-v2", client.get("/api/v3/from-v2").bodyAsText())
    }

    @Test
    fun versionPolicyLinksAndCallMetadataMatchWithoutDuplicateHeaders() = testApplication {
        val policy = DeprecationPolicy(futureSince) {
            sunset = futureSunset
            migrationGuide("/migration")
            successor("/fixed")
            successor { call -> "/dynamic/${call.pathParameters["id"]!!.encodeURLPathPart()}" }
            successor { call ->
                call.application.href(
                    V2,
                    VersioningPerson(call.pathParameters["id"]!!, "full view"),
                )
            }
        }
        application {
            install(Resources)
            routing {
                versionedApi(VersionSpec(V1, policy), VersionSpec(V2)) {
                    versioningIntegrationRoutes()
                }
            }
        }

        val response = client.get("/api/v1/links/example%20id")
        assertEquals(HttpStatusCode.OK, response.status)
        val values = response.bodyAsText().lines()
        assertEquals("${futureSince.epochSeconds}", values[0])
        assertEquals(futureSunset.toString(), values[1])
        assertEquals("/migration", values[2])
        assertEquals(6, values.size)
        assertEquals("/fixed", values[3])
        assertEquals("/dynamic/example%20id", values[4])
        assertTrue(values[5].startsWith("/api/v2/people/example%20id?"), values[5])
        assertTrue(values[5].contains("full%20view") || values[5].contains("full+view"), values[5])
        assertEquals("@${values[0]}", response.headers["Deprecation"])
        assertEquals("Wed, 01 Jul 2099 00:00:00 GMT", response.headers["Sunset"])
        assertEquals(
            listOf(
                "</migration>; rel=\"deprecation\"",
                "</fixed>; rel=\"successor-version\"",
                "</dynamic/example%20id>; rel=\"successor-version\"",
                "<${values[5]}>; rel=\"successor-version\"",
            ),
            response.headers.getAll(HttpHeaders.Link),
        )
    }

    @Test
    fun nearestNestedPolicyReplacesTheEntireVersionPolicy() = testApplication {
        var retiredHandlerRuns = 0
        val retiredOuter = DeprecationPolicy(Instant.parse("2000-01-01T00:00:00Z")) {
            sunset = Instant.parse("2001-01-01T00:00:00Z")
            retireAtSunset = true
            successor("/outer-fixed")
        }
        val dynamicInner = DeprecationPolicy(futureSince) {
            successor { call -> "/inner/${call.pathParameters["id"]}" }
        }
        val dynamicOuter = DeprecationPolicy(futureSince) {
            successor { call -> "/outer/${call.pathParameters["id"]}" }
        }
        val fixedInner = DeprecationPolicy(Instant.parse("2100-01-01T00:00:00Z")) {
            successor("/inner-fixed")
        }

        application {
            routing {
                versionedApi(VersionSpec(V1, retiredOuter), VersionSpec(V2, dynamicOuter)) {
                    get("/outer-retired") {
                        retiredHandlerRuns++
                        call.respondText("must not run")
                    }
                    deprecated(dynamicInner) {
                        get("/dynamic-inner/{id}") {
                            call.respondText(call.deprecation!!.successors.single())
                        }
                    }
                    deprecated(fixedInner) {
                        get("/fixed-inner") {
                            call.respondText(call.deprecation!!.successors.single())
                        }
                    }
                    get("/dynamic-outer/{id}") {
                        call.respondText(call.deprecation!!.successors.single())
                    }
                }
            }
        }

        val retired = client.get("/api/v1/outer-retired")
        assertEquals(HttpStatusCode.Gone, retired.status)
        assertEquals("@${Instant.parse("2000-01-01T00:00:00Z").epochSeconds}", retired.headers["Deprecation"])
        assertEquals(listOf("</outer-fixed>; rel=\"successor-version\""), retired.headers.getAll(HttpHeaders.Link))
        assertEquals(0, retiredHandlerRuns)

        val dynamicChild = client.get("/api/v1/dynamic-inner/42")
        assertEquals(HttpStatusCode.OK, dynamicChild.status)
        assertEquals("/inner/42", dynamicChild.bodyAsText())
        assertEquals("@${futureSince.epochSeconds}", dynamicChild.headers["Deprecation"])
        assertNull(dynamicChild.headers["Sunset"])
        assertEquals(listOf("</inner/42>; rel=\"successor-version\""), dynamicChild.headers.getAll(HttpHeaders.Link))

        val fixedChild = client.get("/api/v2/fixed-inner")
        assertEquals(HttpStatusCode.OK, fixedChild.status)
        assertEquals("/inner-fixed", fixedChild.bodyAsText())
        assertEquals("@${Instant.parse("2100-01-01T00:00:00Z").epochSeconds}", fixedChild.headers["Deprecation"])
        assertEquals(listOf("</inner-fixed>; rel=\"successor-version\""), fixedChild.headers.getAll(HttpHeaders.Link))

        val dynamicParent = client.get("/api/v2/dynamic-outer/7")
        assertEquals("/outer/7", dynamicParent.bodyAsText())
        assertEquals(listOf("</outer/7>; rel=\"successor-version\""), dynamicParent.headers.getAll(HttpHeaders.Link))
    }

    @Test
    fun duplicateVersionDeclarationsFailDuringApplicationSetup() {
        assertFailsWith<IllegalArgumentException> {
            testApplication {
                application {
                    routing {
                        versionedApi(VersionSpec(V1), VersionSpec(V1)) {}
                    }
                }
                client.get("/api/v1/anything")
            }
        }
    }

    @Test
    fun hrefSuccessorsEncodeClientPathValuesWithoutInjectingHeaders() = testApplication {
        val policy = DeprecationPolicy(futureSince) {
            successor { call -> call.application.href(V2, UnsafeValue(call.pathParameters["value"]!!)) }
        }
        application {
            install(Resources)
            routing {
                versionedApi(VersionSpec(V1, policy), VersionSpec(V2)) {
                    get<UnsafeValue> { call.respondText(call.deprecation!!.successors.single()) }
                }
            }
        }

        val values = listOf("space value", "café", "[brackets]", "quoted\"value", "greater>than", "\r\nInjected: yes")
        for (value in values) {
            val response = client.get("/api/v1/unsafe/${value.encodeURLPathPart()}")
            assertEquals(HttpStatusCode.OK, response.status, "value: $value")
            val target = response.bodyAsText()
            assertTrue(target.startsWith("/api/v2/unsafe/"), target)
            assertTrue(target.all { it.code in 0x21..0x7e }, target)
            assertFalse(
                target.contains('[') || target.contains(']') || target.contains('"') || target.contains('>'),
                target
            )
            assertEquals(
                listOf("<$target>; rel=\"successor-version\""),
                response.headers.getAll(HttpHeaders.Link),
            )
            assertFalse(response.headers.names().any { it.equals("Injected", ignoreCase = true) })
        }
    }

    @Test
    fun hrefIncludesParentRouteWhenVersionedApiIsNested() = testApplication {
        application {
            install(Resources)
            routing {
                route("/internal") {
                    versionedApi(VersionSpec(V2)) {
                        get<VersioningPerson> { person ->
                            call.respondText(call.application.href(V2, person, basePath = "/internal"))
                        }
                    }
                }
            }
        }

        val generated = client.get("/internal/api/v2/people/Maeve?view=full").bodyAsText()
        assertEquals("/internal/api/v2/people/Maeve?view=full", generated)
        assertEquals(HttpStatusCode.OK, client.get(generated).status)
    }

    @Test
    fun hrefRejectsInvalidBasePaths() = testApplication {
        application {
            install(Resources)
            for (basePath in listOf(
                "relative",
                "//external",
                "/internal?query",
                "/internal#fragment",
                "/internal\r\nInjected: yes",
                "/internal/%ZZ",
            )) {
                assertFailsWith<IllegalArgumentException> {
                    href(V2, VersioningPerson("Maeve", "full"), basePath)
                }
            }
        }
    }
}