# API Versioning

Version Ktor routes under `/api/v1`, `/api/v2`, and later versions. Define shared routes once, then use
`from` and `before` for routes that change between versions.

## Installation

Add Maven Central to your repositories and add API Versioning and Ktor Resources to your Ktor application.
Resource classes need the Kotlin serialization plugin.

```kotlin
plugins {
    kotlin("plugin.serialization")
}

dependencies {
    implementation("io.github.depthbomb.ktor:apiversioning:0.2.0")
    implementation("io.ktor:ktor-server-resources:3.6.3")
}
```

## Version routes

Install Ktor's `Resources` plugin and wrap your routes in `versionedApi`. It registers the block under
each version's `/api/vN` prefix.

```kotlin
import io.github.depthbomb.ktor.apiversioning.*
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.resources.Resources
import io.ktor.server.resources.get
import io.ktor.server.response.respondText
import io.ktor.server.routing.*

val V1 = ApiVersion(1)
val V2 = ApiVersion(2)

@Resource("/users")
class Users {
    @Resource("{id}")
    class ById(val parent: Users = Users(), val id: Long)
}

fun Route.userRoutes() {
    get<Users> { call.respondText("all users") }

    before(V2) {
        get<Users.ById> { call.respondText("v1 user ${it.id}") }
    }
    from(V2) {
        get<Users.ById> { call.respondText("v2 user ${it.id}") }
    }
}

fun Application.module() {
    install(Resources)
    routing {
        versionedApi(VersionSpec(V1), VersionSpec(V2)) {
            userRoutes()
        }
    }
}
```

`before(V2)` adds routes only to versions before v2. `from(V2)` adds routes to v2 and later versions in
the `versionedApi` block. Both helpers are ordinary `Route` extensions and find the nearest version in the route tree,
so they work in route functions declared in any file without extra parameters. Call them while `versionedApi` is
building
routes; calling them outside that setup or after it completes throws `IllegalStateException`. Avoid registering the
same method and path in overlapping version ranges; the library does not check for those collisions.
If both ranges register the same method and path, Ktor selects the first registered matching route.

## Deprecate a version

Pass a `DeprecationPolicy` to a version's `VersionSpec` to add deprecation headers and optional retirement
behavior to its routes. Configure its migration guide and successors with the policy builder.

```kotlin
import kotlin.time.Instant

VersionSpec(
    version = V1,
    deprecation = DeprecationPolicy(
        since = Instant.parse("2027-01-01T00:00:00Z"),
    ) {
        sunset = Instant.parse("2027-07-01T00:00:00Z")
        migrationGuide("https://example.com/migrating")
        successor("/api/v2/users")
    },
)
```

Matched routes send `Deprecation`, `Sunset` when configured, and `Link` headers for the migration guide and
successors. Set `retireAtSunset = true` to return `410 Gone` at the sunset date. A nested `deprecated(policy)` route
replaces the version's entire policy instead of merging with it, so a nested policy without a sunset keeps that
route available even when the version policy retires at sunset. `migrationGuide("/docs/migration")` replaces the
old `docs` setting.

## Build links

Ktor's `href()` does not include the API version prefix, so pass the version to
`application.href()`:

```kotlin
application.href(V2, Users()) // "/api/v2/users"
application.href(V2, Users(), basePath = "/internal") // "/internal/api/v2/users"
```