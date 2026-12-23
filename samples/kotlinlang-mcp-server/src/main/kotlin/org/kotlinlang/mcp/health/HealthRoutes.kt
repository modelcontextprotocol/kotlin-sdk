package org.kotlinlang.mcp.health

import io.ktor.server.response.*
import io.ktor.server.routing.*

/** Neither endpoint checks a backend, so an Algolia outage does not take every replica out of rotation. */
internal fun Route.healthRoutes() {
    get("/health") {
        call.respondText("OK")
    }

    get("/ready") {
        call.respondText("READY")
    }
}
