package io.legado.web

import io.legado.app.data.entities.BookSource
import io.legado.app.help.engine.EngineContext
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.service.SettingService
import io.legado.web.service.SourceConfigService
import io.legado.web.service.SourceService
import io.legado.web.service.UserService
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JsLibAccountScopeTest {
    private val library = """
        var libraryMarker = 'empty';
        function remember(value) { libraryMarker = value; }
        function recall() { return libraryMarker; }
    """.trimIndent()
    private val read = "(global.marker || 'empty') + '/' + recall()"

    @Test
    fun sharedSourceKeepsAccountStateAndClearsItOnLogoutRefreshAndLibraryReplacement() = runBlocking {
        val dir = Files.createTempDirectory("jslib-accounts-").toFile()
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:$dir/test.db", "", "", 1))
        val settings = SettingService()
        val users = UserService(settings)
        val sources = SourceService(settings, users)
        val configuration = SourceConfigService(sources)
        val admin = users.register("library-first", "dummy-password", null).let { UserPrincipal(it.id, it.username, it.role) }
        val reader = users.adminCreate(admin.id, "library-second", "dummy-password").let { UserPrincipal(it.id, it.username, it.role) }
        settings.update(mapOf(SettingService.ALLOW_USER_SOURCES to "true"))
        val input = BookSource(bookSourceUrl = "https://source.example.test", bookSourceName = "Local source", jsLib = library)
        val privateId = sources.save(admin, null, input, false)
        val request = SourceService.PublicSyncRequest(listOf(privateId))
        suspend fun publish() {
            val preview = sources.syncPublic(admin, request, false)
            sources.syncPublic(admin, request.copy(revision = preview.revision), true)
        }
        publish()
        val sharedId = sources.list(reader).single().id

        suspend fun action(user: UserPrincipal, script: String): String? {
            val source = sources.get(user, sharedId).source
            val result = configuration.runAction(user, source, script, emptyMap())
            assertTrue(result.ok, result.message)
            return result.result
        }
        suspend fun mark(user: UserPrincipal, value: String) {
            assertEquals("$value/$value", action(user, "globalThis.marker = '$value'; remember('$value'); $read"))
        }
        try {
            mark(admin, "amber")
            assertEquals("empty/empty", action(reader, read))
            mark(reader, "violet")
            assertEquals("amber/amber", action(admin, read))
            assertEquals("violet/violet", action(reader, read))

            configuration.logout(admin, sources.get(admin, sharedId).source)
            assertEquals("empty/empty", action(admin, read))
            assertEquals("violet/violet", action(reader, read))
            mark(admin, "amber")
            action(reader, "source.refreshJSLib(); 'refreshed'")
            assertEquals("empty/empty", action(reader, read))
            assertEquals("amber/amber", action(admin, read))
            mark(reader, "violet")

            // Switch away and back before executing the source again to check that old state is discarded.
            sources.save(admin, privateId, input.copy(jsLib = "$library\n// revised"), false)
            publish()
            sources.save(admin, privateId, input, false)
            publish()
            assertEquals("empty/empty", action(admin, read))
            assertEquals("empty/empty", action(reader, read))
        } finally {
            sources.removePublic(admin, listOf(sharedId))
            users.delete(admin.id, reader.id)
            dir.deleteRecursively()
        }
    }

    @Test
    fun draftsAndUserlessEvaluationsHaveOnlyExecutionLocalState() {
        val draft = BookSource(bookSourceUrl = "https://draft.example.test", jsLib = library)
        val write = "globalThis.marker = 'local'; remember('local'); $read"
        assertEquals("local/local", draft.evalJS(write))
        assertEquals("empty/empty", draft.evalJS(read))
        for (userId in listOf(0L, 1L)) {
            EngineContext.with(EngineContext(userId)) {
                assertEquals("local/local", draft.evalJS(write))
                assertEquals("local/local", draft.evalJS(read))
            }
            EngineContext.with(EngineContext(userId)) {
                assertEquals("empty/empty", draft.evalJS(read))
            }
        }
    }
}
