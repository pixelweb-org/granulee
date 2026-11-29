package io.granulee.mcp

import io.granulee.BadRequestException
import io.granulee.NotFoundException
import io.granulee.clickhouse.ChException
import io.granulee.user.Account
import io.granulee.user.AccountAuthentication
import io.granulee.user.CurrentUser
import io.modelcontextprotocol.common.McpTransportContext
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport
import io.modelcontextprotocol.spec.McpSchema
import jakarta.annotation.PreDestroy
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.info.BuildProperties
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The MCP server: one endpoint an agent talks to over HTTP ("Streamable HTTP" without sessions; every request
 * carries its token and is answered by itself). The protocol is the SDK's; a call arrives here as a route like any
 * other, so the security rules for /mcp and the test that walks every route see it.
 */
@RestController
class McpEndpoint(private val tools: McpTools, private val access: McpAccess, build: ObjectProvider<BuildProperties>) {
    private val log = LoggerFactory.getLogger(McpEndpoint::class.java)

    private val transport = HttpServletStatelessServerTransport.builder()
        .messageEndpoint(PATH)
        // The tool may run on another thread than the request's, so the account travels with the call.
        .contextExtractor { McpTransportContext.create(CurrentUser.account()?.let { mapOf(ACCOUNT to it) } ?: emptyMap()) }
        .build()

    private val server = McpServer.sync(transport)
        .serverInfo("granulee", build.ifAvailable?.version ?: "dev")
        .instructions(INSTRUCTIONS)
        .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
        .tools(tools.all.map(::specification))
        .build()

    @RequestMapping(PATH)
    fun handle(request: HttpServletRequest, response: HttpServletResponse) = transport.service(request, response)

    @PreDestroy
    fun close() = server.close()

    private fun specification(tool: McpTool): SyncToolSpecification = SyncToolSpecification.builder()
        .tool(
            McpSchema.Tool.builder().name(tool.name).title(tool.title).description(tool.description)
                .inputSchema(
                    mapOf(
                        "type" to "object",
                        "properties" to tool.params.associate { it.name to mapOf("type" to "string", "description" to it.description) },
                        "required" to tool.params.filter { it.required }.map { it.name },
                    ),
                )
                // Nothing here changes anything, on Granulee or on the ClickHouse server.
                .annotations(McpSchema.ToolAnnotations(tool.title, true, false, true, false, null))
                .build(),
        )
        .callHandler { context, request -> call(tool, context.get(ACCOUNT) as? Account, McpArgs(request.arguments().orEmpty())) }
        .build()

    private fun call(tool: McpTool, account: Account?, args: McpArgs): McpSchema.CallToolResult {
        if (account == null) return failed("Not signed in")
        if (tool.runsQueries && !access.settings(account.id).allowQueries) {
            return failed("Running queries over MCP is switched off for this account. The user can allow it in Granulee under MCP access. Until then, use analyze_query, which only plans a query.")
        }
        // Everything a user owns is looked up through the signed-in account of the thread.
        val holder = SecurityContextHolder.getContext()
        val before = holder.authentication
        holder.authentication = AccountAuthentication(account)
        return try {
            McpSchema.CallToolResult.builder().addTextContent(tools.json(tool.handler(args))).isError(false).build()
        } catch (e: NotFoundException) {
            failed(e.message)
        } catch (e: BadRequestException) {
            failed(e.message)
        } catch (e: ChException) {
            failed("ClickHouse: ${e.message}")
        } catch (e: Exception) {
            log.error("MCP tool {} failed", tool.name, e)
            failed("Granulee could not answer this call: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (before == null) SecurityContextHolder.clearContext() else holder.authentication = before
        }
    }

    private fun failed(message: String?) = McpSchema.CallToolResult.builder().addTextContent(message ?: "Failed").isError(true).build()

    companion object {
        const val PATH = "/mcp"
        private const val ACCOUNT = "granulee.account"

        private val INSTRUCTIONS = """
            Granulee watches ClickHouse servers: it scans their tables and system.query_log, recommends storage changes, measures such changes in trials on a sample of the data, and takes a table's costliest queries apart with advice on writing them better.

            To optimize the queries of an application:
            1. list_sources, then list_tables, to find the data source and the tables the code queries.
            2. list_costly_queries for a table shows which logged queries cost the most; get_query gives one in full with its advice and rewrites. Find the query in the code by its table and column names.
            3. analyze_query plans any SELECT you give it, including one that never ran, without executing it. Use it to check a query in the code and each rewrite you consider.
            4. If the user has allowed it, compare_queries runs the original and the rewrite in turns and says whether the rewrite is faster and returns the same rows.

            When the query cannot be written better, the table may be the problem: get_recommendations, get_table_usage and get_index_usage say what Granulee would change about keys, codecs and indexes, and get_trial_plan what a trial of such a change would look like. Trials are started by the user in Granulee, never from here; get_trial reads the result of one that has run.

            Everything is read-only. Sizes are bytes, durations milliseconds.
        """.trimIndent()
    }
}
