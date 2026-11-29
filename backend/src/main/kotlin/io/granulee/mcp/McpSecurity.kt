package io.granulee.mcp

import io.granulee.user.AccountAuthentication
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.invoke
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.AuthorizationFilter
import org.springframework.web.filter.OncePerRequestFilter
import java.util.concurrent.ConcurrentHashMap

/**
 * Slows guessing of tokens down: after twenty refused tokens from an address, the address waits a minute, and twice
 * as long after every further one, up to fifteen minutes. Kept in memory: a restart forgets it.
 */
class McpThrottle {
    private class Entry(var failures: Int = 0, var blockedUntil: Long = 0, var lastAt: Long = 0)

    private val entries = ConcurrentHashMap<String, Entry>()

    /** Epoch seconds; a test moves it. */
    internal var clock: () -> Long = { System.currentTimeMillis() / 1000 }

    fun waitSeconds(address: String): Long = ((entries[address]?.blockedUntil ?: 0) - clock()).coerceAtLeast(0)

    fun failed(address: String) {
        val now = clock()
        if (entries.size > MAX_ENTRIES) entries.entries.removeIf { now - it.value.lastAt > FORGET_AFTER }
        entries.compute(address) { _, old ->
            val entry = old?.takeIf { now - it.lastAt <= FORGET_AFTER } ?: Entry()
            entry.failures++
            entry.lastAt = now
            if (entry.failures >= LIMIT) entry.blockedUntil = now + (60L shl (entry.failures - LIMIT).coerceAtMost(4)).coerceAtMost(MAX_WAIT)
            entry
        }
    }

    private companion object {
        const val LIMIT = 20
        const val MAX_WAIT = 900L
        const val FORGET_AFTER = 3600L
        const val MAX_ENTRIES = 10_000
    }
}

/** Turns the bearer token of an MCP request into its account. The session cookie of a browser is not looked at here. */
class McpTokenFilter(private val access: McpAccess, private val throttle: McpThrottle) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val address = request.remoteAddr.orEmpty()
        val wait = throttle.waitSeconds(address)
        if (wait > 0) {
            response.setHeader("Retry-After", wait.toString())
            return McpSecurityConfiguration.error(response, HttpStatus.TOO_MANY_REQUESTS, "Too many refused tokens. Try again later.")
        }
        val header = request.getHeader("Authorization").orEmpty()
        if (header.startsWith("Bearer ", ignoreCase = true)) {
            val account = access.resolve(header.substring(7).trim())
            // Spring Security empties the holder again when the request is over.
            if (account != null) SecurityContextHolder.getContext().authentication = AccountAuthentication(account) else throttle.failed(address)
        }
        chain.doFilter(request, response)
    }
}

/**
 * The MCP endpoint has rules of its own, apart from the page's API: it takes a token an agent sends as
 * `Authorization: Bearer`, and nothing else. No cookie signs in here, so there is nothing a foreign web page could
 * ride on and no CSRF token to ask for. The other way round, a token opens nothing under /api.
 */
@Configuration
class McpSecurityConfiguration {
    @Bean
    fun mcpThrottle() = McpThrottle()

    @Bean
    @Order(1)
    fun mcpFilterChain(http: HttpSecurity, access: McpAccess, throttle: McpThrottle): SecurityFilterChain {
        http {
            securityMatcher(McpEndpoint.PATH, McpEndpoint.PATH + "/**")
            authorizeHttpRequests { authorize(anyRequest, authenticated) }
            csrf { disable() }
            sessionManagement { sessionCreationPolicy = SessionCreationPolicy.STATELESS }
            formLogin { disable() }
            httpBasic { disable() }
            logout { disable() }
            exceptionHandling {
                // One answer for no token, a wrong or revoked one, MCP switched off and an account that may not sign in.
                authenticationEntryPoint = org.springframework.security.web.AuthenticationEntryPoint { _, response, _ ->
                    response.setHeader("WWW-Authenticate", "Bearer")
                    error(response, HttpStatus.UNAUTHORIZED, "A valid MCP token is needed. Create one in Granulee under MCP access, and check that MCP access is switched on.")
                }
            }
            addFilterBefore<AuthorizationFilter>(McpTokenFilter(access, throttle))
        }
        http.requestCache { it.disable() }
        return http.build()
    }

    companion object {
        fun error(response: HttpServletResponse, status: HttpStatus, message: String) {
            response.status = status.value()
            response.contentType = "application/json"
            response.characterEncoding = "UTF-8"
            response.writer.write("""{"message":"$message"}""")
        }
    }
}
