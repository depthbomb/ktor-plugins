package io.github.depthbomb.ktor.apiversioning

import io.github.depthbomb.ktor.deprecation.deprecation
import io.ktor.resources.*
import io.ktor.server.resources.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

internal val V1 = ApiVersion(1)
internal val V2 = ApiVersion(2)
internal val V3 = ApiVersion(3)

@Resource("/users")
internal class Users {
    @Resource("{id}")
    internal class ById(val parent: Users = Users(), val id: Long)
}

@Resource("/people/{name}")
internal class VersioningPerson(val name: String, val view: String)

@Resource("/unsafe/{value}")
internal class UnsafeValue(val value: String)

internal fun Route.userRoutes() {
    get<Users> { call.respondText("all users") }

    before(V2) {
        get<Users.ById> { call.respondText("v1 shape of user ${it.id}") }
    }
    from(V2) {
        get<Users.ById> { call.respondText("v2 shape of user ${it.id}") }
    }
}

internal fun Route.versioningIntegrationRoutes() = versioningIntegrationLevelOne()

private fun Route.versioningIntegrationLevelOne() = versioningIntegrationLevelTwo()

private fun Route.versioningIntegrationLevelTwo() {
    get("/plain") {
        call.respondText(if (call.deprecation == null) "plain:unmarked" else "plain:deprecated")
    }
    before(V2) {
        get("/before-v2") { call.respondText("before-v2") }
    }
    from(V2) {
        get("/from-v2") { call.respondText("from-v2") }
    }
    before(V3) {
        from(V2) {
            get("/v2-only") { call.respondText("v2-only") }
        }
    }
    from(V1) {
        before(V3) {
            get("/through-v2") { call.respondText("through-v2") }
        }
    }
    get<VersioningPerson> { person -> call.respondText("${person.name}: ${person.view}") }
    get("/links/{id}") {
        val info = requireNotNull(call.deprecation)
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