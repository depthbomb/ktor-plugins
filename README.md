| Name                                 | Description                                                                                           |
|--------------------------------------|-------------------------------------------------------------------------------------------------------|
| [RateLimiter](ratelimiter/README.md) | Share a request quota across routes, charge different costs, or acquire tokens from application code. |
| [CSRF tokens](csrf/README.md)        | Issue a session-bound token when rendering a form and validate it before a state change.              |
| [Signed URLs](signedurls/README.md)  | Issue a link for a specific path and query, optionally set an expiration, and validate it in a route. |
| [Abort](abort/README.md)             | Stop a route by throwing an HTTP exception with a status and an optional message.                     |
| [Deprecation](deprecation/README.md) | Mark a route as deprecated, link to its successors, and optionally retire it at sunset.               |
| [API Versioning](apiversioning/README.md) | Serve Ktor routes under versioned `/api/vN` paths, with helpers for shared and version-specific routes. |

## Build

The project uses Kotlin 2.5.0, Ktor 3.6.3, and a JDK 21 toolchain. Run `./gradlew build` from the project root, or
`.\gradlew.bat build` in PowerShell. To test one plugin, run `./gradlew :ratelimiter:test`, `./gradlew :csrf:test`,
`./gradlew :signedurls:test`, `./gradlew :abort:test`, `./gradlew :deprecation:test`, or `./gradlew :apiversioning:test`.
