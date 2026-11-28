package io.granulee.optimizer

import io.granulee.explain.QueryExplain
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/sources/{id}/databases/{db}/tables/{table}/query-optimizer")
class QueryOptimizerController(private val optimizer: QueryOptimizerService) {

    @GetMapping
    fun queries(@PathVariable id: String, @PathVariable db: String, @PathVariable table: String): TableQueries = optimizer.queries(id, db, table)

    /** Runs a query or one of its subqueries on the server, read-only and with a time limit. */
    @PostMapping("/run")
    fun run(@PathVariable id: String, @PathVariable db: String, @PathVariable table: String, @RequestBody request: PartRequest): PartRun =
        optimizer.run(id, request.sql, request.database)

    @PostMapping("/rows")
    fun rows(@PathVariable id: String, @PathVariable db: String, @PathVariable table: String, @RequestBody request: PartRequest): PartRows =
        optimizer.rows(id, request.sql, request.database)

    @PostMapping("/explain")
    fun explain(@PathVariable id: String, @PathVariable db: String, @PathVariable table: String, @RequestBody request: PartRequest): QueryExplain =
        optimizer.explain(id, db, table, request.sql, request.database)

    @PostMapping("/compare")
    fun compare(@PathVariable id: String, @PathVariable db: String, @PathVariable table: String, @RequestBody request: CompareRequest): Comparison =
        optimizer.compare(id, request.original, request.rewrite, request.database)
}
