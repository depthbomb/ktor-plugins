package io.github.depthbomb.ktor.deprecation

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.resources.*
import io.ktor.server.application.*
import io.ktor.server.resources.*
import io.ktor.server.response.*
import io.ktor.server.routing.routing
import io.ktor.server.testing.*
import kotlin.test.*
import kotlin.time.Instant

@Resource("/v1/files/{name}")
private class LegacyFile(val name: String)

@Resource("/v2/files")
private class Files {
    @Resource("{name}")
    class ByName(val parent: Files, val name: String, val view: String)
}

class DeprecationResourcesTest {
    @Test
    fun typedRouteAdvertisesNavigableSuccessor() = testApplication {
        application {
            install(Resources)
            routing {
                deprecated(DeprecationPolicy(since = Instant.fromEpochSeconds(0)) {
                    successor { call ->
                        call.application.href(Files.ByName(Files(), call.pathParameters["name"]!!, "full view"))
                    }
                }) {
                    get<LegacyFile> { file ->
                        assertEquals("shared file", file.name)
                        call.respondText(call.deprecation!!.successors.single())
                    }
                }
                post<LegacyFile> { file ->
                    assertNull(call.deprecation)
                    call.respondText(file.name)
                }
                deprecated(DeprecationPolicy(Instant.fromEpochSeconds(0)) {
                    sunset = Instant.fromEpochSeconds(1)
                    retireAtSunset = true
                }) {
                    delete<LegacyFile> { error("Retired resource handler ran") }
                }
                get<Files.ByName> { file ->
                    call.respondText("${file.name}: ${file.view}")
                }
            }
        }

        val path = "/v1/files/shared%20file"
        val legacy = client.get(path)
        assertEquals(HttpStatusCode.OK, legacy.status)
        assertEquals("@0", legacy.headers["Deprecation"])
        val successor = legacy.bodyAsText()
        assertTrue(successor.startsWith("/v2/files/shared%20file?"))
        assertEquals("<$successor>; rel=\"successor-version\"", legacy.headers[HttpHeaders.Link])
        assertEquals("shared file: full view", client.get(successor).bodyAsText())

        val sibling = client.post(path)
        assertEquals("shared file", sibling.bodyAsText())
        assertNull(sibling.headers["Deprecation"])
        val retired = client.delete(path)
        assertEquals(HttpStatusCode.Gone, retired.status)
        assertEquals("Thu, 01 Jan 1970 00:00:01 GMT", retired.headers["Sunset"])
    }
}
