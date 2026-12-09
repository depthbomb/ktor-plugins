# Deprecation

Mark an endpoint or route group as deprecated, point clients to its successors, and optionally retire it at sunset.

## Installation

Add Maven Central to your repositories and add the plugin to your Ktor application.

```kotlin
dependencies {
    implementation("io.github.depthbomb.ktor:deprecation:0.1.0")
}
```

## Group deprecated routes

Import `io.github.depthbomb.ktor.deprecation.*`. Define a policy once and wrap the routes that share it.

```kotlin
val legacyUsers = DeprecationPolicy(since = Instant.parse("2027-01-01T00:00:00Z")) {
    sunset = Instant.parse("2027-07-01T00:00:00Z")
    migrationGuide("/docs/users-v2")
    retireAtSunset = true
}

routing {
    deprecated(legacyUsers) {
        get("/v1/users") { call.respond(listUsers()) }
        get("/v1/users/{id}") { call.respond(loadUser(call.pathParameters["id"]!!)) }
    }
}
```

Use `kotlin.time.Instant` with whole seconds. Clients receive the `Deprecation` header even before the effective
date. A configured sunset adds `Sunset`, and each guide or successor adds a `Link` header. Use `successor("/v2")` for
a fixed destination, or return `null` from a resolver to skip a link. Handlers can read the dates and resolved links
through `call.deprecation`. A nested `deprecated` block replaces the entire enclosing policy. Each group binds
its policy when routes are registered. If you reassign a policy variable, subsequent groups use the new value.

By default the handler keeps serving after sunset. With `retireAtSunset = true`, requests that pass authentication
receive an empty `410 Gone` with the same headers starting at the deadline.

## Ktor Resources

With `ktor-server-resources`, the Kotlin serialization plugin, and `install(Resources)`, put `get<T>`,
`post<T>`, or other typed routes inside the same wrapper. You can also construct the policy inline.
Use Ktor's `href` to build a successor from a resource
instance so path and query values are encoded by the same serializer the destination route uses.

```kotlin
import io.ktor.resources.Resource
import io.ktor.server.resources.get
import io.ktor.server.resources.href

@Resource("/v1/users/{id}")
class LegacyUser(val id: String)

@Resource("/v2/users/{id}")
class User(val id: String)

// Inside routing { ... }
deprecated(DeprecationPolicy(since = deprecationDate) {
    successor { call -> call.application.href(User(call.pathParameters["id"]!!)) }
}) {
    get<LegacyUser> { user -> call.respond(loadUser(user.id)) }
}
```
