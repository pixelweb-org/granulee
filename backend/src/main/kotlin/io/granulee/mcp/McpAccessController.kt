package io.granulee.mcp

import io.granulee.user.CurrentUser
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** A token as the page lists it: never the token, never its hash. */
data class McpTokenDto(val id: String, val name: String, val createdAt: String, val lastUsedAt: String?)

data class McpAccessDto(val enabled: Boolean, val allowQueries: Boolean, val tokens: List<McpTokenDto>)

data class McpSwitches(val enabled: Boolean? = null, val allowQueries: Boolean? = null)

data class NewMcpToken(val name: String = "")

/** The answer to making a token: the only time the token itself leaves the server. */
data class CreatedMcpToken(val token: String, val info: McpTokenDto)

private fun McpToken.toDto() = McpTokenDto(id, name, createdAt, lastUsedAt)

/** One's own MCP access, set up from the page. Needs the session like the rest of /api; an MCP token does not reach it. */
@RestController
@RequestMapping("/api/mcp")
class McpAccessController(private val access: McpAccess) {
    private fun dto(userId: String) = access.settings(userId).let { McpAccessDto(it.enabled, it.allowQueries, access.tokens(userId).map { t -> t.toDto() }) }

    @GetMapping
    fun get(): McpAccessDto = dto(CurrentUser.id())

    @PutMapping
    fun change(@RequestBody switches: McpSwitches): McpAccessDto {
        val userId = CurrentUser.id()
        access.change(userId, switches.enabled, switches.allowQueries)
        return dto(userId)
    }

    @PostMapping("/tokens")
    fun create(@RequestBody token: NewMcpToken): CreatedMcpToken = access.create(CurrentUser.id(), token.name).let { (secret, stored) -> CreatedMcpToken(secret, stored.toDto()) }

    @DeleteMapping("/tokens/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun revoke(@PathVariable id: String) = access.revoke(CurrentUser.id(), id)
}
