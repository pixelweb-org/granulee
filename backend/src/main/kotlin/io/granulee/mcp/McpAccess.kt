package io.granulee.mcp

import io.granulee.BadRequestException
import io.granulee.NotFoundException
import io.granulee.user.Account
import io.granulee.user.Sessions
import io.granulee.user.UserStorage
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** What a user allows agents to do over MCP. Nobody has a row until they change something: the default is off. */
data class McpSettings(
    val userId: String,
    val enabled: Boolean = false,
    /** Agents may run a SELECT on the user's ClickHouse servers to time it. Without it they only read and plan. */
    val allowQueries: Boolean = false,
)

/** An access token of an agent. Only the SHA-256 of the token is stored, so a copy of the storage opens nothing. */
data class McpToken(val id: String, val userId: String, val name: String, val tokenHash: String, val createdAt: String, val lastUsedAt: String? = null)

/** Where the MCP settings and tokens are kept. */
interface McpStorage {
    fun settings(userId: String): McpSettings?

    fun saveSettings(settings: McpSettings)

    fun tokens(userId: String): List<McpToken>

    fun findToken(tokenHash: String): McpToken?

    fun addToken(token: McpToken)

    fun touchToken(id: String, lastUsedAt: String)

    /** Removes one of a user's tokens; false when the user has none by that id. */
    fun removeToken(userId: String, id: String): Boolean
}

/**
 * Each user's MCP access: whether it is on, what agents may do, and the tokens they sign in with. A token is shown
 * once, when it is made. It opens the MCP endpoint and nothing else, and only while its account may sign in, has a
 * password of its own and has MCP switched on.
 */
@Component
class McpAccess(private val storage: McpStorage, private val users: UserStorage) {
    private val random = SecureRandom()

    /** A test moves it. */
    internal var clock: () -> Instant = Instant::now

    fun settings(userId: String): McpSettings = storage.settings(userId) ?: McpSettings(userId)

    fun change(userId: String, enabled: Boolean?, allowQueries: Boolean?): McpSettings {
        val now = settings(userId)
        return now.copy(enabled = enabled ?: now.enabled, allowQueries = allowQueries ?: now.allowQueries).also(storage::saveSettings)
    }

    fun tokens(userId: String): List<McpToken> = storage.tokens(userId)

    /** A new token for an agent. The first of the pair is the token itself, which exists nowhere else afterwards. */
    fun create(userId: String, name: String): Pair<String, McpToken> {
        val label = name.trim()
        if (label.isEmpty() || label.length > MAX_NAME) throw BadRequestException("Give the token a name of up to $MAX_NAME characters, such as the agent or the computer it is for")
        if (storage.tokens(userId).size >= MAX_TOKENS) throw BadRequestException("You have $MAX_TOKENS tokens. Revoke one you no longer use first.")
        val token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val stored = McpToken(UUID.randomUUID().toString(), userId, label, Sessions.hash(token), clock().toString())
        storage.addToken(stored)
        return token to stored
    }

    fun revoke(userId: String, id: String) {
        if (!storage.removeToken(userId, id)) throw NotFoundException("Token $id does not exist")
    }

    /** The account a token stands for, or null: an unknown or revoked token, MCP switched off, or an account that may not sign in. */
    fun resolve(token: String): Account? {
        if (!token.startsWith(PREFIX)) return null
        val stored = storage.findToken(Sessions.hash(token)) ?: return null
        val user = users.find(stored.userId)?.takeIf { it.active && !it.mustChangePassword } ?: return null
        if (!settings(user.id).enabled) return null
        val now = clock()
        // Not on every call: once a minute tells idle from in use well enough.
        if (stored.lastUsedAt == null || Instant.parse(stored.lastUsedAt).isBefore(now.minusSeconds(60))) storage.touchToken(stored.id, now.toString())
        return Account(user.id, user.username, user.role, mustChangePassword = false, sessionHash = "")
    }

    companion object {
        const val PREFIX = "grn_"
        const val MAX_TOKENS = 20
        const val MAX_NAME = 60
    }
}
