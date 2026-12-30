package io.legado.web

import io.legado.app.utils.GSON
import io.legado.web.auth.NotFoundException
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.db.TtsEngines
import io.legado.web.db.dbQuery
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import io.legado.web.service.SettingService
import io.legado.web.service.SourceService
import io.legado.web.service.TtsService
import io.legado.web.service.UserService
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProviderTtsStorageTest {
    @Test
    fun doubaoAndTencentDefaultsSurviveSaveAndLoad() = runBlocking {
        val dir = Files.createTempDirectory("tts-defaults-").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${dir.absolutePath}/test.db", "", "", 1))
        val settings = SettingService()
        val service = TtsService(SourceService(settings, UserService(settings)))
        val user = UserPrincipal(1, "owner", "admin")
        val doubao = TtsService.ProviderEngineInput(name = "Doubao", provider = "doubao", voice = " ", apiKey = " test-key ")
        val tencent = TtsService.ProviderEngineInput(
            name = "Tencent", provider = "tencent", voice = " ", apiKey = " test-key ", secretId = " test-id ", region = " ",
        )
        service.saveProvider(user, null, doubao)
        service.saveProvider(user, null, tencent)

        val loaded = service.list(user).associate { it.name to service.getProvider(user, it.id) }
        assertEquals(doubao.copy(voice = "zh_female_cancan_uranus_bigtts", apiKey = "", hasApiKey = true), loaded["Doubao"])
        assertEquals(
            tencent.copy(voice = "501002", apiKey = "", secretId = "test-id", region = "ap-guangzhou", hasApiKey = true),
            loaded["Tencent"],
        )
        assertEquals(listOf("test-key", "test-key"), service.backup(user).map { it.provider!!.apiKey })
    }

    @Test
    fun legacyVoicesRemainListableAndEditableWithoutReplacingSavedKeys() = runBlocking {
        val dir = Files.createTempDirectory("tts-legacy-").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${dir.absolutePath}/test.db", "", "", 1))
        val settings = SettingService()
        val service = TtsService(SourceService(settings, UserService(settings)))
        val user = UserPrincipal(1, "owner", "admin")
        val ids = listOf("default_zh", "default_en").map { voice ->
            service.saveProvider(user, null, TtsService.ProviderEngineInput(name = voice, provider = "xiaomi", apiKey = "legacy-secret"))
            dbQuery {
                val row = TtsEngines.selectAll().where { TtsEngines.name eq voice }.single()
                val root = com.google.gson.JsonParser.parseString(row[TtsEngines.json]).asJsonObject
                root.getAsJsonObject("provider").apply {
                    addProperty("voice", voice)
                    remove("model")
                }
                TtsEngines.update({ TtsEngines.id eq row[TtsEngines.id] }) { it[json] = root.toString() }
                row[TtsEngines.id].value
            }
        }

        assertEquals(setOf("default_zh", "default_en"), service.list(user).map { it.voice }.toSet())
        ids.forEachIndexed { index, id ->
            val config = service.getProvider(user, id)
            assertEquals(listOf("default_zh", "default_en")[index], config.voice)
            assertTrue(config.hasApiKey)
            assertEquals("", config.apiKey)
            val saved = service.saveProvider(user, id, config.copy(voice = "mimo_default"))
            assertEquals("mimo_default", saved.voice)
        }
        assertEquals(listOf("legacy-secret", "legacy-secret"), service.backup(user).map { it.provider!!.apiKey })
    }

    @Test
    fun modelSurvivesSaveEditBackupJsonAndRestoreWithoutReturningSavedKey() = runBlocking {
        val dir = Files.createTempDirectory("tts-model-").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${dir.absolutePath}/test.db", "", "", 1))
        val settings = SettingService()
        val service = TtsService(SourceService(settings, UserService(settings)))
        val user = UserPrincipal(1, "owner", "admin")
        val input = TtsService.ProviderEngineInput(name = "Fish", provider = "fishaudio", apiKey = "test-secret", model = "s2-pro")
        val saved = service.saveProvider(user, null, input)
        assertEquals("s2-pro", saved.model)
        assertEquals("", saved.apiKey)
        assertTrue(saved.hasApiKey)
        val id = service.list(user).single().id
        val edited = service.saveProvider(user, id, saved.copy(model = "drama-3"))
        assertEquals("drama-3", edited.model)
        assertFalse(GSON.toJson(edited).contains("test-secret"))
        val backup = service.backup(user).single()
        val wire = GSON.toJson(backup)
        val decoded = GSON.fromJson(wire, TtsService.BackupEngine::class.java)
        service.delete(user, id)
        service.restore(user, listOf(decoded))
        val restored = service.getProvider(user, service.list(user).single().id)
        assertEquals("drama-3", restored.model)
        assertEquals("test-secret", service.backup(user).single().provider!!.apiKey)
        assertEquals("", restored.apiKey)
    }

    @Test
    fun discoveryRejectsAnotherOwnersIdBeforeUsingSavedCredentials() = runBlocking {
        val dir = Files.createTempDirectory("tts-owner-").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${dir.absolutePath}/test.db", "", "", 1))
        val settings = SettingService()
        val service = TtsService(SourceService(settings, UserService(settings)))
        val owner = UserPrincipal(1, "owner", "admin")
        val other = UserPrincipal(2, "other", "admin")
        service.saveProvider(owner, null, TtsService.ProviderEngineInput(name = "Azure", provider = "azure", region = "eastus", apiKey = "test-secret"))
        val id = service.list(owner).single().id
        assertFailsWith<NotFoundException> { service.providerVoices(other, TtsService.ProviderVoicesInput(id = id)) }
        assertFailsWith<NotFoundException> { service.testProvider(other, id, TtsService.ProviderEngineInput(provider = "azure", region = "eastus"), "test", 10) }
        assertEquals(emptyList(), service.list(other))
        val metadata = service.providers().first { it.id == "azure" }
        assertTrue(metadata.needsRegion)
        assertFalse(metadata.needsSecretId)
        val fish = service.providers().first { it.id == "fishaudio" }
        assertEquals("s2.1-pro-free", fish.defaultModel)
    }
}
