package io.github.depthbomb.ktor.apiversioning

import io.github.depthbomb.ktor.deprecation.DeprecationPolicy
import io.github.depthbomb.ktor.deprecation.deprecated
import io.ktor.server.application.*
import io.ktor.server.resources.*
import io.ktor.server.routing.*
import io.ktor.util.*
import java.net.URI

/** URL prefix used by [Route.versionedApi] for all versioned routes. */
public const val API_PREFIX: String = "/api"

private val versionKey = AttributeKey<ApiVersion>("ApiVersion")
private val versionSetupKey = AttributeKey<Boolean>("ApiVersionSetup")

private class VersionRouteSelector : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int) = RouteSelectorEvaluation.Transparent
}

private fun Route.apiVersionForSetup(): ApiVersion {
    var route: Route? = this
    while (route != null) {
        val version = route.attributes.getOrNull(versionKey)
        if (version != null) {
            check(route.attributes.getOrNull(versionSetupKey) == true) {
                "from() and before() only work during versionedApi route setup"
            }

            return version
        }

        route = route.parent
    }

    error("from() and before() only work inside versionedApi")
}

/**
 * A numeric API version used to construct versioned route segments and compare version ranges.
 *
 * The [segment] is formed by prefixing [number] with `v`, so `ApiVersion(2)` produces `v2`.
 *
 * @property number Numeric value used for ordering and to form [segment].
 */
@JvmInline
public value class ApiVersion(public val number: Int) : Comparable<ApiVersion> {
    /**
     * Compares this version to [other] by their numeric [number] values.
     *
     * @param other Version to compare with this one.
     * @return A negative value, zero, or a positive value as this version is earlier than, equal to, or later than
     *   [other].
     */
    override fun compareTo(other: ApiVersion): Int = number.compareTo(other.number)

    /** URL path segment for this version, formed as `v` followed by [number]. */
    public val segment: String get() = "v$number"
}

/**
 * Configuration for one API version registered by [Route.versionedApi].
 *
 * @property version Version whose routes are mounted under [ApiVersion.segment].
 * @property deprecation Optional policy applied to all routes registered for this version.
 */
public data class VersionSpec(
    public val version: ApiVersion,
    public val deprecation: DeprecationPolicy? = null,
)

/**
 * Registers [build] once for each [specs] entry under `/api/<version segment>`.
 *
 * Each specification gets a separate transparent route scope with its version available to [Route.from] and
 * [Route.before]. When a specification has a deprecation policy, it is applied to the routes registered for that
 * version.
 *
 * @receiver Route beneath which the `/api` route tree is created.
 * @param specs Versions to register. Each version must be unique; an empty list creates no version-specific routes.
 * @param build Routes to register for each version.
 * @throws IllegalArgumentException if [specs] contains the same version more than once.
 */
public fun Route.versionedApi(vararg specs: VersionSpec, build: Route.() -> Unit) {
    require(specs.map { it.version }.toSet().size == specs.size) { "Duplicate API version" }

    route(API_PREFIX) {
        for ((val version, val deprecation) in specs) {
            route(version.segment) {
                val versionRoute = createChild(VersionRouteSelector()).apply {
                    attributes.put(versionKey, version)
                    attributes.put(versionSetupKey, true)
                }
                try {
                    if (deprecation == null) {
                        versionRoute.build()
                    } else {
                        versionRoute.deprecated(deprecation, build)
                    }
                } finally {
                    versionRoute.attributes.put(versionSetupKey, false)
                }
            }
        }
    }
}

/**
 * Registers [build] when the current version is [first] or a later version.
 *
 * Use this helper while building routes beneath [Route.versionedApi]. Without an enclosing active versioned API
 * setup, it throws [IllegalStateException] during setup; calling it after setup also throws. The comparison is numeric,
 * and the block is not invoked for earlier versions.
 *
 * @receiver Route beneath which the selected routes are registered.
 * @param first Earliest version that includes the routes in [build].
 * @param build Routes to register when the current version is greater than or equal to [first].
 * @throws IllegalStateException if this route is outside the active [Route.versionedApi] setup.
 */
public fun Route.from(first: ApiVersion, build: Route.() -> Unit) {
    if (apiVersionForSetup() >= first) build()
}

/**
 * Registers [build] only for versions earlier than [removedIn].
 *
 * Use this helper while building routes beneath [Route.versionedApi]. Without an enclosing active versioned API
 * setup, it throws [IllegalStateException] during setup; calling it after setup also throws. The comparison is numeric,
 * and the block is not invoked for [removedIn] or later versions.
 *
 * @receiver Route beneath which the selected routes are registered.
 * @param removedIn First version that excludes the routes in [build].
 * @param build Routes to register when the current version is earlier than [removedIn].
 * @throws IllegalStateException if this route is outside the active [Route.versionedApi] setup.
 */
public fun Route.before(removedIn: ApiVersion, build: Route.() -> Unit) {
    if (apiVersionForSetup() < removedIn) build()
}

/**
 * Builds a URL for a Ktor resource with the API prefix and the given version segment.
 *
 * @receiver Application used by Ktor Resources to build the resource URL.
 * @param version API version whose segment is prepended to the resource URL.
 * @param resource Typed Ktor resource to build a URL for.
 * @return The URL formed from [API_PREFIX], [ApiVersion.segment], and Ktor's resource URL.
 */
public inline fun <reified T : Any> Application.href(version: ApiVersion, resource: T): String =
    href(version, resource, "")

/**
 * Builds a URL for a Ktor resource beneath a nested route group and the given version segment.
 *
 * @receiver Application used by Ktor Resources to build the resource URL.
 * @param version API version whose segment is prepended to the resource URL.
 * @param resource Typed Ktor resource to build a URL for.
 * @param basePath Absolute path of the route groups surrounding [Route.versionedApi], or empty when mounted at the root.
 *   A trailing slash is ignored.
 * @return The URL formed from [basePath], [API_PREFIX], [ApiVersion.segment], and Ktor's resource URL.
 * @throws IllegalArgumentException if [basePath] is not an absolute path or contains a query, fragment, or invalid URL
 *   characters.
 */
public inline fun <reified T : Any> Application.href(version: ApiVersion, resource: T, basePath: String): String {
    val baseUri = URI.create(basePath)
    require(
        basePath.isEmpty() ||
                (
                    basePath.startsWith('/') &&
                    !basePath.startsWith("//") &&
                    baseUri.rawAuthority == null &&
                    baseUri.rawQuery == null &&
                    baseUri.rawFragment == null
                )
    ) {
        "basePath must be an absolute ASCII path without a query or fragment"
    }

    return "${basePath.trimEnd('/')}$API_PREFIX/${version.segment}${href(resource)}"
}

