package io.github.depthbomb.ktor.apiversioning

import io.github.depthbomb.ktor.deprecation.DeprecationPolicy
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.resources.*
import io.ktor.server.application.*
import io.ktor.server.resources.*
import io.ktor.server.resources.Resources
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlin.test.*
import kotlin.time.Instant

val V1 = ApiVersion(1)
val V2 = ApiVersion(2)

@Resource("/users")
class Users {
    @Resource("{id}")
    class ById(val parent: Users = Users(), val id: Long)
}

context(_: ApiVersion)
fun Route.userRoutes() {
    // Unchanged across versions: declare once.
    get<Users> { call.respondText("all users") }

    // Changed in v2: the two ranges must not overlap.
    before(V2) {
        get<Users.ById> { call.respondText("v1 shape of user ${it.id}") }
    }
    from(V2) {
        get<Users.ById> { call.respondText("v2 shape of user ${it.id}") }
    }
}

fun Application.apiModule() {
    routing {
        versionedApi(
            VersionSpec(
                V1,
                DeprecationPolicy(since = Instant.parse("2099-01-01T00:00:00Z")) {
                    sunset = Instant.parse("2099-07-01T00:00:00Z")
                },
            ),
            VersionSpec(V2),
        ) {
            userRoutes()
        }
    }
}

class ApiVersioningTest {
    @Test
    fun `each version gets its own behavior and headers`() = testApplication {
        application {
            install(Resources)
            apiModule()
        }

        val v1 = client.get("/api/v1/users/7")
        assertEquals("v1 shape of user 7", v1.bodyAsText())
        assertEquals("@${Instant.parse("2099-01-01T00:00:00Z").epochSeconds}", v1.headers["Deprecation"])

        val v2 = client.get("/api/v2/users/7")
        assertEquals("v2 shape of user 7", v2.bodyAsText())
        assertNull(v2.headers["Deprecation"])

        assertEquals("all users", client.get("/api/v1/users").bodyAsText())
        assertEquals("all users", client.get("/api/v2/users").bodyAsText())
    }
}
