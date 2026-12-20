package com.homecore.server

import com.homecore.server.api.HomeCoreJson
import com.homecore.server.api.MessageResponse
import com.homecore.server.api.BEARER_PROVIDER
import com.homecore.server.api.healthRoutes
import com.homecore.server.api.restApi
import com.homecore.server.api.webSocketApi
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.bearer
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import org.slf4j.event.Level

/** Ktor module: plugins plus the HTTP, REST and WebSocket routes. Used by `main` and by the tests. */
fun Application.homecoreModule(ctx: ServerContext) {
    val appLog = environment.log
    install(ContentNegotiation) {
        json(HomeCoreJson)
    }
    install(Authentication) {
        bearer(BEARER_PROVIDER) {
            realm = "HomeCore"
            authenticate { credential ->
                if (ctx.tokens.verify(credential.token)) UserIdPrincipal("token") else null
            }
        }
    }
    install(WebSockets) {
        pingPeriodMillis = 30_000L
        timeoutMillis = 60_000L
        maxFrameSize = 1024L * 1024L
        masking = false
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            appLog.error("Unhandled error on ${call.request.local.uri}", cause)
            call.respond(HttpStatusCode.InternalServerError, MessageResponse("Internal server error"))
        }
    }
    install(CallLogging) {
        level = Level.INFO
    }
    routing {
        healthRoutes(ctx)
        webSocketApi(ctx)
        restApi(ctx)
    }
}
