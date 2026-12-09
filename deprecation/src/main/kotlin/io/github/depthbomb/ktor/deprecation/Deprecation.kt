package io.github.depthbomb.ktor.deprecation

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.*
import kotlinx.coroutines.job
import kotlin.time.Instant

/**
 * The deprecation dates and links advertised for one request. Read this snapshot from [ApplicationCall.deprecation].
 *
 * The nearest marked route supplies the entire policy. Its successor callbacks have already run by the time
 * the handler reads this object, so the handler sees the same targets that the plugin added to the response.
 */
public class DeprecationInfo internal constructor(
    /** Effective date advertised in the `Deprecation` header, including when that date is still in the future. */
    public val since: Instant,
    /** Expected retirement date advertised in the `Sunset` header, or null if the route has no announced deadline. */
    public val sunset: Instant?,
    /** Target of the `deprecation` link to migration instructions, or null if no guide was configured. */
    public val migrationGuide: String?,
    /** Targets of the `successor-version` links in declaration order. Empty when this call has no successor. */
    public val successors: List<String>,
    /** Whether the plugin responds with `410 Gone` at or after [sunset], before the endpoint handler runs. */
    public val retireAtSunset: Boolean,
)

private val infoKey = AttributeKey<DeprecationInfo>("io.github.depthbomb.ktor.deprecation.info")

private class DeprecationSelector : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
        RouteSelectorEvaluation.Transparent
}

private val routingCallKey = AttributeKey<RoutingCall>("io.github.depthbomb.ktor.deprecation.routingCall")
private val captureRoutingCall = createApplicationPlugin("io.github.depthbomb.ktor.deprecation.captureRoutingCall") {
    val subscription = application.monitor.subscribe(RoutingRoot.RoutingCallStarted) { call ->
        call.attributes.put(routingCallKey, call)
    }
    application.coroutineContext.job.invokeOnCompletion { subscription.dispose() }
}

private class GroupConfig {
    lateinit var policy: DeprecationPolicy
}

private val routePlugin = createRouteScopedPlugin("io.github.depthbomb.ktor.deprecation", ::GroupConfig) {
    val policy = pluginConfig.policy
    on(AuthenticationChecked) { call ->
        if (call.isHandled) {
            return@on
        }

        val info = policy.fixedInfo ?: policy.resolve(call.attributes[routingCallKey])
        call.attributes.put(infoKey, info)
        call.response.header("Deprecation", policy.deprecationHeader)

        if (policy.sunsetHeader != null) {
            call.response.header("Sunset", policy.sunsetHeader)
        }

        for (header in policy.fixedLinkHeaders) {
            call.response.header(HttpHeaders.Link, header)
        }

        if (policy.fixedInfo == null) {
            for (target in info.successors) {
                call.response.header(HttpHeaders.Link, successorHeader(target))
            }
        }

        if (info.retireAtSunset && info.sunset != null && policy.clock.now() >= info.sunset) {
            call.respond(HttpStatusCode.Gone)
        }
    }
}

/**
 * The nearest marked route's dates and resolved links for this call. Returns null on unmarked routes and
 * before the plugin processes the call. Reading this property in a handler reuses the resolved snapshot.
 */
public val ApplicationCall.deprecation: DeprecationInfo? get() = attributes.getOrNull(infoKey)

/**
 * Group routes under [policy] without adding a URL segment. Ordinary routes and Ktor Resources routes such as
 * `get<T>` can share the same block. A nested group replaces the entire enclosing policy for its routes.
 *
 * ```kotlin
 * val legacy = DeprecationPolicy(since = Instant.parse("2027-01-01T00:00:00Z")) {
 *     migrationGuide("/docs/search-migration")
 * }
 * deprecated(legacy) {
 *     get("/v1/search") { call.respondText("results") }
 *     get("/v1/suggest") { call.respondText("suggestions") }
 * }
 * ```
 *
 * @param policy The policy value to bind at registration. Reassigning the caller's variable affects future registrations.
 * @param build Registers one or more routes beneath this group.
 * @return The group route on which [build] ran.
 */
public fun Route.deprecated(policy: DeprecationPolicy, build: Route.() -> Unit): Route {
    if (policy.fixedInfo == null) {
        val app = application
        synchronized(app) {
            if (app.pluginOrNull(captureRoutingCall) == null) {
                app.install(captureRoutingCall)
            }
        }
    }

    return createChild(DeprecationSelector()).apply {
        install(routePlugin) { this.policy = policy }
        build()
    }
}
