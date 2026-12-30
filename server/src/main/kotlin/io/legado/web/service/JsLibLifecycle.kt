package io.legado.web.service

import com.script.ScriptBindings
import io.legado.app.data.entities.BaseSource
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

internal fun JdbcTransaction.clearJsLibAfterCommit(sourceClass: Class<out BaseSource>, id: Long) {
    registerInterceptor(object : StatementInterceptor {
        override fun afterCommit(transaction: Transaction) {
            ScriptBindings.removeSharedGlobalStatesBySource(sourceClass, id)
        }
    })
}
