package io.granulee.mcp

import io.granulee.ApiSecurityTest
import io.granulee.SignedIn
import io.granulee.source.SourceInput
import io.granulee.source.SourceService
import io.granulee.user.Role
import io.granulee.user.User
import io.granulee.user.UserStorage
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.McpSyncClient
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport
import io.modelcontextprotocol.spec.McpSchema
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.http.HttpRequest
import java.nio.file.Files
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The MCP endpoint as an agent meets it: the application listening on a port, and the SDK's client talking to it
 * over HTTP the way Claude Code or another agent does. What a token may reach is ApiSecurityTest's business; this
 * one is about the protocol working from the handshake to a tool's answer.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ApiSecurityTest.Stubs::class)
class McpClientTest {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            val dir = Files.createTempDirectory("granulee-mcp-test").toString()
            registry.add("granulee.data-dir") { dir }
        }
    }

    @LocalServerPort var port: Int = 0
    @Autowired lateinit var users: UserStorage
    @Autowired lateinit var access: McpAccess
    @Autowired lateinit var sources: SourceService

    private fun client(token: String): McpSyncClient = McpClient.sync(
        HttpClientStreamableHttpTransport.builder("http://localhost:$port").endpoint(McpEndpoint.PATH)
            .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer $token")).build(),
    ).requestTimeout(Duration.ofSeconds(20)).build()

    private fun McpSchema.CallToolResult.text() = (content().single() as McpSchema.TextContent).text()

    @Test
    fun `an MCP client connects with a token, lists the tools and calls them`() {
        users.add(User("u-ann", "ann", "no password signs in here", Role.USER, active = true, mustChangePassword = false, createdAt = "2026-11-29T10:00:00Z"))
        val source = SignedIn.`as`("u-ann") { sources.create(SourceInput(name = "prod", protocol = "http", host = "clickhouse.test", port = 8123, username = "granulee")) }
        access.change("u-ann", enabled = true, allowQueries = null)
        val (token, _) = access.create("u-ann", "test client")

        client(token).use { client ->
            val hello = client.initialize()
            assertEquals("granulee", hello.serverInfo().name())
            assertTrue("list_sources" in hello.instructions())

            val tools = client.listTools().tools()
            assertEquals(14, tools.size)
            assertTrue(tools.all { it.description().length > 40 && it.annotations().readOnlyHint() == true }, tools.toString())
            assertEquals(listOf("source", "database", "table"), tools.single { it.name() == "get_trial_plan" }.inputSchema()["required"])

            val listed = client.callTool(McpSchema.CallToolRequest("list_sources", emptyMap()))
            assertFalse(listed.isError())
            assertTrue(source.id in listed.text() && "clickhouse.test" in listed.text(), listed.text())

            val analysis = client.callTool(McpSchema.CallToolRequest("analyze_query", mapOf("source" to source.id, "sql" to "SELECT * FROM analytics.events")))
            assertFalse(analysis.isError(), analysis.text())
            assertTrue("select-star" in analysis.text(), analysis.text())

            val refused = client.callTool(McpSchema.CallToolRequest("run_query", mapOf("source" to source.id, "sql" to "SELECT 1")))
            assertTrue(refused.isError() && "switched off" in refused.text(), refused.text())
            val absent = client.callTool(McpSchema.CallToolRequest("get_trial_plan", mapOf("source" to "not-anns", "database" to "analytics", "table" to "events")))
            assertTrue(absent.isError() && "does not exist" in absent.text(), absent.text())
        }

        // Without a token that opens the endpoint there is no handshake.
        assertFailsWith<Exception> { client("grn_not-a-token").use { it.initialize() } }
    }
}
