package io.modelcontextprotocol.kotlin.sdk.conformance.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.sse.SSE
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.conformance.versionNegotiationForRun
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

@OptIn(ExperimentalMcpApi::class)
internal suspend fun runAuthClient(serverUrl: String) {
    val httpClient = HttpClient(CIO) {
        install(SSE)
        followRedirects = false
    }

    var accessToken: String? = null
    var authAttempts = 0
    // A 401 repeats discovery: the server may have moved to another authorization server.
    var cachedDiscovery: DiscoveryResult? = null
    val credentialsByIssuer = mutableMapOf<String?, ClientCredentials>()
    var requestedScope: String? = null

    httpClient.plugin(HttpSend).intercept { request ->
        // Add existing token if available
        if (accessToken != null) {
            request.headers.remove(HttpHeaders.Authorization)
            request.headers.append(HttpHeaders.Authorization, "Bearer $accessToken")
        }

        val response = execute(request)
        val status = response.response.status

        // Determine if we need to (re-)authorize
        val needsAuth = status == HttpStatusCode.Unauthorized
        val wwwAuth = response.response.headers[HttpHeaders.WWWAuthenticate] ?: ""
        val stepUpScope = if (status == HttpStatusCode.Forbidden) parseStepUpScope(wwwAuth) else null
        val needsStepUp = stepUpScope != null

        if ((needsAuth || needsStepUp) && authAttempts < 3) {
            authAttempts++

            // Otherwise the interceptor sends the rejected token to the authorization server.
            if (needsAuth) accessToken = null
            val discovery = cachedDiscovery.takeUnless { needsAuth }
                ?: discoverOAuthMetadata(httpClient, serverUrl, extractParam(wwwAuth, "resource_metadata"))
            cachedDiscovery = discovery

            // Validate PRM resource matches server URL (RFC 8707)
            val discoveredResource = discovery.resourceUrl
            if (discoveredResource != null) {
                val normalizedResource = discoveredResource.trimEnd('/')
                val normalizedServerUrl = serverUrl.trimEnd('/')
                val matches = normalizedServerUrl == normalizedResource ||
                    normalizedServerUrl.startsWith("$normalizedResource/")
                require(matches) {
                    "PRM resource mismatch: resource='$discoveredResource' does not match server URL='$serverUrl'"
                }
            }

            val metadata = discovery.asMetadata

            val authEndpoint = metadata["authorization_endpoint"]?.jsonPrimitive?.content
                ?: error("No authorization_endpoint in metadata")
            val tokenEndpoint = metadata["token_endpoint"]?.jsonPrimitive?.content
                ?: error("No token_endpoint in metadata")

            val tokenEndpointAuthMethods = metadata["token_endpoint_auth_methods_supported"]
                ?.jsonArray?.map { it.jsonPrimitive.content }
                ?: listOf("client_secret_post")
            val tokenAuthMethod = tokenEndpointAuthMethods.firstOrNull() ?: "client_secret_post"

            // Verify PKCE support
            verifyPkceSupport(metadata)

            val creds = credentialsByIssuer.getOrPut(metadata["issuer"]?.jsonPrimitive?.content) {
                resolveClientCredentials(httpClient, metadata)
            }

            // Determine scope
            val scope = if (needsStepUp) {
                unionScopes(requestedScope, stepUpScope)
            } else {
                val wwwAuthScope = extractParam(wwwAuth, "scope")
                selectScope(wwwAuthScope, discovery.scopesSupported)
            }
            requestedScope = scope

            // PKCE
            val codeVerifier = generateCodeVerifier()
            val codeChallenge = generateCodeChallenge(codeVerifier)

            // CSRF state parameter
            val state = UUID.randomUUID().toString()

            // Build authorization URL
            val authUrl = buildAuthorizationUrl(
                authEndpoint,
                creds.clientId,
                CALLBACK_URL,
                codeChallenge,
                scope,
                discovery.resourceUrl,
                state,
            )

            // Follow the authorization redirect to get auth code
            val authCode = followAuthorizationRedirect(httpClient, authUrl, CALLBACK_URL, state, metadata)

            // Exchange code for tokens
            accessToken = exchangeCodeForTokens(
                httpClient,
                tokenEndpoint,
                authCode,
                creds.clientId,
                creds.clientSecret,
                CALLBACK_URL,
                codeVerifier,
                tokenAuthMethod,
                discovery.resourceUrl,
            )

            // Retry the original request with the token
            request.headers.remove(HttpHeaders.Authorization)
            request.headers.append(HttpHeaders.Authorization, "Bearer $accessToken")
            execute(request)
        } else {
            response
        }
    }

    httpClient.use { client ->
        val transport = StreamableHttpClientTransport(client, serverUrl)
        val mcpClient = Client(
            clientInfo = Implementation("test-auth-client", "1.0.0"),
            options = ClientOptions(
                capabilities = ClientCapabilities(),
                versionNegotiation = versionNegotiationForRun(),
            ),
        )
        mcpClient.connect(transport)
        mcpClient.listTools()
        mcpClient.callTool(CallToolRequest(CallToolRequestParams(name = "test-tool")))
        mcpClient.close()
    }
}
