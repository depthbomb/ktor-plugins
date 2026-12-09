package io.github.depthbomb.ktor.deprecation

import io.ktor.server.routing.*
import java.net.URI
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.*
import kotlin.time.*

private class FixedSuccessor(val target: String) : (RoutingCall) -> String {
    override fun invoke(call: RoutingCall): String = target
}

/**
 * Builder for a [DeprecationPolicy]. Set dates and register links when constructing the policy.
 * By default the plugin advertises only the effective date and leaves the route available.
 * Percent-encode brackets in query and fragment data, for example `?tag%5B%5D=ktor` for the key `tag[]`.
 */
public class DeprecationConfig internal constructor() {
    /**
     * Expected retirement time, sent as an HTTP date in GMT in the `Sunset` header. Defaults to null.
     * Use a whole second at or after the deprecation date, with a UTC year from 0000 through 9999.
     */
    public var sunset: Instant? = null

    /**
     * Set to true to send an empty `410 Gone` with the configured dates and links at or after [sunset].
     * This requires a sunset date. Authentication runs first, and a retired request skips the endpoint handler.
     * The default is false, so the handler continues serving after the advertised sunset.
     */
    public var retireAtSunset: Boolean = false

    internal var guide: String? = null
    internal val successors = mutableListOf<(RoutingCall) -> String?>()
    internal var clock: Clock = Clock.System

    /**
     * Advertise [target] as a `Link` with relation `deprecation`. A later call replaces the previous guide.
     *
     * @param target Absolute or relative URI reference. Percent-encode spaces and non-ASCII characters.
     * @throws IllegalArgumentException when constructing the policy if the target is empty or invalid.
     */
    public fun migrationGuide(target: String) {
        guide = validateTarget(target)
    }

    /**
     * Append a fixed [target] to the route's `successor-version` links. Call this once for each replacement
     * that applies to every request, for example `successor("/v2/search")`.
     *
     * @param target Absolute or relative URI reference. Percent-encode spaces and non-ASCII characters.
     * @throws IllegalArgumentException when constructing the policy if the target is empty or invalid.
     */
    public fun successor(target: String) {
        successors.add(FixedSuccessor(validateTarget(target)))
    }

    /**
     * Append a request-specific `successor-version` link. The plugin runs [resolve] once per matched call
     * that reaches the deprecation check, after authentication and before deciding whether to return `410 Gone`.
     *
     * An invalid result raises [IllegalArgumentException] while handling the request. Resolver failures propagate
     * before the plugin adds its headers or the endpoint handler runs.
     *
     * @param resolve Returns an absolute or relative ASCII URI reference, or null to omit this link.
     *   Use the call's `pathParameters` to read matched path values. With Ktor Resources installed,
     *   `call.application.href(resource)` builds an encoded target from a typed resource.
     */
    public fun successor(resolve: (RoutingCall) -> String?) {
        successors.add { call -> resolve(call)?.let(::validateTarget) }
    }
}

private val httpDate =
    DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)
private val httpDateRange = Instant.parse("0000-01-01T00:00:00Z")..Instant.parse("9999-12-31T23:59:59Z")

/**
 * A reusable policy for one or more [deprecated] route groups. The constructor validates the dates and snapshots
 * the builder settings. Successor callbacks are evaluated separately for each request.
 *
 * @property since Effective instant advertised as `Deprecation: @<epoch-seconds>`, including before that instant.
 *   Use a whole second with at most 15 decimal digits of Unix time.
 * @param configure Optional sunset, retirement behavior, migration guide, and successors.
 * @throws IllegalArgumentException for an unrepresentable date, a sunset earlier than [since],
 *   retirement without a sunset, or an invalid fixed link.
 */
public class DeprecationPolicy public constructor(
    public val since: Instant,
    configure: DeprecationConfig.() -> Unit = {},
) {
    private val sunset: Instant?
    private val retireAtSunset: Boolean
    private val guide: String?
    private val resolvers: List<(RoutingCall) -> String?>
    internal val clock: Clock
    internal val sunsetHeader: String?
    internal val deprecationHeader: String
    internal val fixedInfo: DeprecationInfo?
    internal val fixedLinkHeaders: List<String>

    init {
        val config = DeprecationConfig().apply(configure)
        sunset = config.sunset
        retireAtSunset = config.retireAtSunset
        guide = config.guide
        resolvers = config.successors.toList()
        clock = config.clock

        require(since.nanosecondsOfSecond == 0 && since.epochSeconds in -999_999_999_999_999..999_999_999_999_999) {
            "since must be a whole second representable as an HTTP Structured Field Date"
        }
        require(!retireAtSunset || sunset != null) { "retireAtSunset requires a sunset date" }
        deprecationHeader = "@${since.epochSeconds}"
        sunsetHeader = sunset?.let {
            require(it >= since && it.nanosecondsOfSecond == 0) { "sunset must be a whole second at or after since" }
            require(it in httpDateRange) { "sunset requires a four-digit UTC year" }
            httpDate.format(it.toJavaInstant())
        }

        fixedInfo = fixedSnapshot()
        fixedLinkHeaders = buildList {
            if (guide != null) {
                add("<$guide>; rel=\"deprecation\"")
            }
            fixedInfo?.successors?.forEach { add(successorHeader(it)) }
        }
    }

    internal fun resolve(call: RoutingCall): DeprecationInfo =
        info(buildList { resolvers.mapNotNullTo(this) { resolve -> resolve(call) } })

    private fun fixedSnapshot(): DeprecationInfo? {
        val targets = buildList {
            for (entry in resolvers) {
                if (entry !is FixedSuccessor) {
                    return null
                }
                add(entry.target)
            }
        }
        return info(targets)
    }

    private fun info(targets: List<String>): DeprecationInfo =
        DeprecationInfo(since, sunset, guide, targets, retireAtSunset)
}

internal fun successorHeader(target: String): String = "<$target>; rel=\"successor-version\""

private fun validateTarget(target: String): String {
    require(target.isNotEmpty() && target.all { it.code in 0x21..0x7e }) {
        "Link target must be a nonempty ASCII URI reference. Percent-encode path data."
    }

    val uri = URI.create(target)
    // java.net.URI also accepts raw brackets in queries, fragments, and opaque scheme-specific parts.
    if (uri.rawQuery.hasBrackets() || uri.rawFragment.hasBrackets() ||
        (uri.isOpaque && uri.rawSchemeSpecificPart.hasBrackets())
    ) {
        throw IllegalArgumentException("Percent-encode brackets outside an IP literal in a link target")
    }

    return target
}

private fun String?.hasBrackets(): Boolean = this != null && any { it == '[' || it == ']' }
