package io.legado.web.service

import io.legado.app.data.entities.HttpTTS
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.engine.EngineContext
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.NotFoundException
import io.legado.web.auth.UserPrincipal
import io.legado.web.db.TtsEngines
import io.legado.web.db.Users
import io.legado.web.db.dbQuery
import io.legado.web.engine.runEngine
import io.legado.app.help.engine.Engine
import io.legado.web.service.tts.EdgeTts
import io.legado.web.service.tts.ProviderTts
import io.legado.web.service.tts.ProviderVoiceDiscovery
import io.legado.web.service.tts.SpeechUpstreamTimeout
import io.legado.web.service.tts.StoredTtsEngine
import okhttp3.Response
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.buffer

/**
 * 在线朗读引擎（App 的 httpTTS）：请求地址规则在服务器上执行，返回音频。
 *
 * 规则中可以执行 JavaScript、访问任意网址，与书源相同，所以只有能添加书源的用户可以导入；
 * 管理员导入的引擎所有用户都可以使用。
 */
class TtsService internal constructor(private val sourceService: SourceService, private val synthesisTimeoutMs: Long) {
    constructor(sourceService: SourceService) : this(sourceService, 90_000)
    data class BackupEngine(val name: String, val http: String? = null, val provider: ProviderEngineInput? = null)

    suspend fun backup(user: UserPrincipal): List<BackupEngine> {
        val rows = dbQuery { TtsEngines.selectAll().where { TtsEngines.userId eq user.id }.toList() }
        return rows.map { row ->
            val provider = providerOf(row[TtsEngines.json])
            if (provider == null) BackupEngine(row[TtsEngines.name], row[TtsEngines.json])
            else BackupEngine(row[TtsEngines.name], provider = ProviderEngineInput(
                row[TtsEngines.name], provider.provider, provider.voice, decrypt(provider.apiKey), provider.secretId, provider.region, model = provider.model,
            ))
        }
    }

    suspend fun restore(user: UserPrincipal, engines: List<BackupEngine>) {
        applyRestore(user, prepareRestore(user, engines))
    }

    data class PreparedRestore(val name: String, val json: String, val provider: Boolean)

    suspend fun prepareRestore(user: UserPrincipal, engines: List<BackupEngine>): List<PreparedRestore> = engines.flatMap { engine ->
        engine.provider?.let { input ->
            val name = input.name.trim().take(255)
            if (name.isEmpty()) throw BadRequestException("请填写名称")
            val old = dbQuery { TtsEngines.selectAll().where { (TtsEngines.userId eq user.id) and (TtsEngines.name eq engine.name) }.firstOrNull() }
                ?.let { providerOf(it[TtsEngines.json]) }
            val config = providerConfig(input, old)
            listOf(PreparedRestore(name, providerJson(name, config.copy(apiKey = encrypt(config.apiKey))), true))
        } ?: engine.http?.let { text ->
            if (!sourceService.canAddSource(user)) throw ForbiddenException("没有导入朗读引擎的权限（与添加书源的权限相同）")
            val t = text.trim()
            val list = when {
                t.startsWith("[") -> GSON.fromJsonArray<HttpTTS>(t).getOrNull()
                t.startsWith("{") -> GSON.fromJsonObject<HttpTTS>(t).getOrNull()?.let { listOf(it) }
                else -> null
            } ?: throw BadRequestException("格式不正确，请粘贴阅读 App 导出的朗读引擎 JSON")
            val valid = list.filter { it.name.isNotBlank() && it.url.isNotBlank() }
            if (valid.isEmpty()) throw BadRequestException("没有有效的朗读引擎（需要 name 和 url）")
            valid.map { PreparedRestore(it.name.take(255), GSON.toJson(it), false) }
        }.orEmpty()
    }

    suspend fun applyRestore(user: UserPrincipal, engines: List<PreparedRestore>) = dbQuery {
        engines.forEach { engine ->
            val old = TtsEngines.selectAll().where { (TtsEngines.userId eq user.id) and (TtsEngines.name eq engine.name) }.firstOrNull()
            // 同名的是阅读 App 格式的引擎时不能原地改成云服务商引擎：按备份替换
            val replace = engine.provider && old != null && storedEngine(old[TtsEngines.json]) is StoredTtsEngine.Http
            if (replace) TtsEngines.deleteWhere { TtsEngines.id eq old[TtsEngines.id] }
            val id = old?.takeUnless { replace }?.get(TtsEngines.id)?.value ?: TtsEngines.insertAndGetId {
                it[userId] = user.id; it[name] = engine.name; it[json] = "{}"
                it[order] = TtsEngines.selectAll().where { TtsEngines.userId eq user.id }.count().toInt()
                it[createdAt] = System.currentTimeMillis()
            }.value
            TtsEngines.update({ TtsEngines.id eq id }) {
                it[json] = if (engine.provider) engine.json else {
                    val root = com.google.gson.JsonParser.parseString(engine.json).asJsonObject
                    root.addProperty("id", id)
                    root.toString()
                }
            }
            if (old != null) {
                val oldLib = (storedEngine(old[TtsEngines.json]) as? StoredTtsEngine.Http)?.engine?.jsLib
                val newLib = (storedEngine(engine.json) as? StoredTtsEngine.Http)?.engine?.jsLib
                if (oldLib != newLib) clearJsLibAfterCommit(HttpTTS::class.java, old[TtsEngines.id].value)
            }
            parsed.remove(id)
        }
    }

    data class TtsEngineDto(
        val id: Long,
        val name: String,
        val url: String,
        val contentType: String?,
        val hasLogin: Boolean,
        /** 自己导入的（可以删除）；否则是管理员提供的公共引擎 */
        val owned: Boolean,
        /** 云服务商引擎为 [ProviderTts.Provider] 的名称，阅读 App 格式的引擎为 null */
        val provider: String? = null,
        val voice: String? = null,
    )

    data class ImportResult(val added: Int, val updated: Int)

    data class SpeechAudio(val bytes: ByteArray, val contentType: String)

    companion object {
        /** 单次朗读的最大字数（前端按段落、句子切分后请求） */
        const val MAX_TEXT = 1000
        private const val MAX_AUDIO = 10L * 1024 * 1024
    }

    private val parsed = ConcurrentHashMap<Long, Pair<String, HttpTTS>>()
    private val stored = object : LinkedHashMap<String, StoredTtsEngine>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StoredTtsEngine>): Boolean = size > 128
    }

    private fun storedEngine(json: String): StoredTtsEngine = synchronized(stored) {
        stored.getOrPut(json) { StoredTtsEngine.parse(json) }
    }

    private fun parse(id: Long, json: String): HttpTTS =
        parsed[id]?.takeIf { it.first == json }?.second
            ?: when (val engine = storedEngine(json)) {
                is StoredTtsEngine.Http -> engine.engine.copy(id = id).also { parsed[id] = json to it }
                is StoredTtsEngine.Provider -> throw NotFoundException("朗读引擎不存在")
            }

    private suspend fun adminIds(): List<Long> = dbQuery {
        Users.select(Users.id).where { Users.role eq "admin" }.map { it[Users.id].value }
    }

    suspend fun list(user: UserPrincipal): List<TtsEngineDto> {
        val admins = adminIds()
        return dbQuery {
            TtsEngines.selectAll()
                .where { (TtsEngines.userId eq user.id) or (TtsEngines.userId inList admins) }
                .orderBy(TtsEngines.order to SortOrder.ASC, TtsEngines.id to SortOrder.ASC)
                .mapNotNull { r ->
                    val p = providerOf(r[TtsEngines.json])
                    // 云服务商引擎用的是创建者自己的 API Key，只有创建者能看到和使用
                    if (p != null && r[TtsEngines.userId] != user.id) return@mapNotNull null
                    val tts = if (p == null) parse(r[TtsEngines.id].value, r[TtsEngines.json]) else null
                    TtsEngineDto(
                        id = r[TtsEngines.id].value,
                        name = r[TtsEngines.name],
                        url = tts?.url.orEmpty(),
                        contentType = tts?.contentType,
                        hasLogin = !tts?.loginUrl.isNullOrBlank(),
                        owned = r[TtsEngines.userId] == user.id,
                        provider = p?.provider,
                        voice = p?.voice,
                    )
                }
        }
    }

    /** 可以使用的引擎（自己的，或管理员的阅读 App 格式引擎）的 json；云服务商引擎只有创建者能用 */
    private suspend fun usableJson(user: UserPrincipal, id: Long): String {
        val admins = adminIds()
        val row = dbQuery {
            TtsEngines.selectAll().where { TtsEngines.id eq id }.firstOrNull()
        } ?: throw NotFoundException("朗读引擎不存在")
        val owner = row[TtsEngines.userId]
        if (owner != user.id && (owner !in admins || providerOf(row[TtsEngines.json]) != null)) {
            throw NotFoundException("朗读引擎不存在")
        }
        return row[TtsEngines.json]
    }

    // ---------------- 内置引擎：Edge 朗读、云服务商（见 tts/EdgeTts、tts/ProviderTts） ----------------

    data class ProviderInfo(
        val id: String,
        val label: String,
        val defaultVoice: String,
        val voices: List<VoiceOption>,
        /** 腾讯云需要 SecretId 和地域 */
        val needsSecretId: Boolean,
        val needsRegion: Boolean,
        val models: List<String>,
        val defaultModel: String,
    )

    data class VoiceOption(val id: String, val name: String, val locale: String = "", val gender: String = "")

    /** 云服务商引擎的编辑内容；读取时不返回 API Key（[hasApiKey]），保存时留空表示不修改 */
    data class ProviderEngineInput(
        val name: String = "",
        val provider: String = "",
        val voice: String = "",
        val apiKey: String = "",
        val secretId: String = "",
        val region: String = "",
        val hasApiKey: Boolean = false,
        val model: String = "",
    )

    fun providers(): List<ProviderInfo> = ProviderTts.Provider.entries.map { p ->
        ProviderInfo(
            id = p.name,
            label = p.label,
            defaultVoice = p.defaultVoice,
            voices = p.voices.map { (id, name) -> VoiceOption(id, name) },
            needsSecretId = p == ProviderTts.Provider.tencent,
            needsRegion = p == ProviderTts.Provider.tencent || p == ProviderTts.Provider.azure,
            models = when (p) { ProviderTts.Provider.fishaudio -> ProviderTts.fishModels; ProviderTts.Provider.xiaomi -> listOf("mimo-v2.5-tts"); else -> emptyList() },
            defaultModel = when (p) { ProviderTts.Provider.fishaudio -> ProviderTts.fishModels.first(); ProviderTts.Provider.xiaomi -> "mimo-v2.5-tts"; else -> "" },
        )
    }

    suspend fun edgeVoices(): List<VoiceOption> =
        EdgeTts.voices().map { VoiceOption(it.id, it.name, it.locale, it.gender) }

    suspend fun edgeSpeak(text: String, voice: String, speed: Int): SpeechAudio {
        val speakText = checkText(text)
        return SpeechAudio(EdgeTts.synthesize(speakText, voice.ifBlank { EdgeTts.DEFAULT_VOICE }, speed), "audio/mpeg")
    }

    /** 行里保存的云服务商配置（API Key 已加密）；普通 httpTTS 引擎返回 null */
    private fun providerOf(json: String): ProviderTts.Config? = when (val engine = storedEngine(json)) {
        is StoredTtsEngine.Http -> null
        is StoredTtsEngine.Provider -> engine.config
    }

    private fun providerJson(name: String, c: ProviderTts.Config): String =
        GSON.toJson(mapOf("name" to name, "url" to "", "provider" to c))

    suspend fun getProvider(user: UserPrincipal, id: Long): ProviderEngineInput {
        val row = dbQuery {
            TtsEngines.selectAll().where { (TtsEngines.id eq id) and (TtsEngines.userId eq user.id) }.firstOrNull()
        } ?: throw NotFoundException("朗读引擎不存在")
        val c = providerOf(row[TtsEngines.json]) ?: throw NotFoundException("朗读引擎不存在")
        return ProviderEngineInput(row[TtsEngines.name], c.provider, c.voice, "", c.secretId, c.region, c.apiKey.isNotEmpty(), c.model)
    }

    /** 整理用户填写的配置；API Key 留空时沿用 [old] 的 */
    private fun providerConfig(input: ProviderEngineInput, old: ProviderTts.Config?): ProviderTts.Config {
        val c = ProviderTts.validate(
            ProviderTts.Config(input.provider, input.voice, input.apiKey, input.secretId, input.region, input.model),
        )
        val key = c.apiKey.ifEmpty { old?.takeIf { it.provider == c.provider }?.let { decrypt(it.apiKey) }.orEmpty() }
        if (key.isEmpty()) throw BadRequestException("请填写 API Key")
        if (c.provider == ProviderTts.Provider.tencent.name && c.secretId.isEmpty()) throw BadRequestException("请填写 SecretId")
        return c.copy(apiKey = key)
    }

    /** 新建（[id] 为空）或修改自己的云服务商引擎；不执行脚本，所有用户都可以添加 */
    suspend fun saveProvider(user: UserPrincipal, id: Long?, input: ProviderEngineInput): ProviderEngineInput {
        val name = input.name.trim().take(255)
        if (name.isEmpty()) throw BadRequestException("请填写名称")
        val old = id?.let { oldId ->
            dbQuery {
                TtsEngines.selectAll().where { (TtsEngines.id eq oldId) and (TtsEngines.userId eq user.id) }.firstOrNull()
            }?.let { providerOf(it[TtsEngines.json]) } ?: throw NotFoundException("朗读引擎不存在")
        }
        val c = providerConfig(input, old)
        val stored = c.copy(apiKey = encrypt(c.apiKey))
        val savedId = dbQuery {
            val sameName = TtsEngines.selectAll()
                .where { (TtsEngines.userId eq user.id) and (TtsEngines.name eq name) }
                .any { it[TtsEngines.id].value != id }
            if (sameName) throw BadRequestException("已有同名的朗读引擎")
            if (id != null) {
                TtsEngines.update({ (TtsEngines.id eq id) and (TtsEngines.userId eq user.id) }) {
                    it[TtsEngines.name] = name
                    it[json] = providerJson(name, stored)
                }
                id
            } else {
                val order = TtsEngines.selectAll().where { TtsEngines.userId eq user.id }.count().toInt()
                TtsEngines.insertAndGetId {
                    it[userId] = user.id
                    it[TtsEngines.name] = name
                    it[json] = providerJson(name, stored)
                    it[TtsEngines.order] = order
                    it[createdAt] = System.currentTimeMillis()
                }.value
            }
        }
        parsed.remove(savedId)
        return getProvider(user, savedId)
    }

    /** 用编辑中的云服务商配置试听；[id] 为正在编辑的引擎（API Key 留空时用已保存的） */
    suspend fun testProvider(user: UserPrincipal, id: Long?, input: ProviderEngineInput, text: String, speed: Int): SpeechAudio {
        val old = id?.let { oldId ->
            dbQuery {
                TtsEngines.selectAll().where { (TtsEngines.id eq oldId) and (TtsEngines.userId eq user.id) }.firstOrNull()
            }?.let { providerOf(it[TtsEngines.json]) } ?: throw NotFoundException("朗读引擎不存在")
        }
        val c = providerConfig(input, old)
        return SpeechAudio(ProviderTts.synthesize(c, checkText(text), speed), "audio/mpeg")
    }

    suspend fun providerVoices(user: UserPrincipal, request: ProviderVoicesInput): ProviderVoiceDiscovery.Page {
        val old = request.id?.let { id ->
            dbQuery { TtsEngines.selectAll().where { (TtsEngines.id eq id) and (TtsEngines.userId eq user.id) }.firstOrNull() }
                ?.let { providerOf(it[TtsEngines.json]) } ?: throw NotFoundException("朗读引擎不存在")
        }
        val input = request.engine ?: old?.let {
            ProviderEngineInput(provider = it.provider, voice = it.voice, secretId = it.secretId, region = it.region, model = it.model)
        } ?: throw BadRequestException("请填写服务商配置")
        val c = if (input.provider in listOf(ProviderTts.Provider.azure.name, ProviderTts.Provider.fishaudio.name)) providerConfig(input, old)
            else ProviderTts.validate(ProviderTts.Config(input.provider, input.voice, region = input.region, model = input.model))
        if (request.page < 1 || request.pageSize !in 1..100 || request.search.length > 200) throw BadRequestException("音色分页参数不正确")
        return ProviderVoiceDiscovery.voices(c, request.search, request.page, request.pageSize)
    }

    data class ProviderVoicesInput(val id: Long? = null, val engine: ProviderEngineInput? = null,
        val search: String = "", val page: Int = 1, val pageSize: Int = 50)

    // ---------------- 云服务商 API Key 加密保存 ----------------

    private val aesKey by lazy {
        SecretKeySpec(MessageDigest.getInstance("SHA-256").digest((Engine.secret + ":tts").toByteArray()), "AES")
    }

    private fun encrypt(plain: String): String {
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        return Base64.getEncoder().encodeToString(iv + cipher.doFinal(plain.toByteArray()))
    }

    private fun decrypt(enc: String): String = try {
        val raw = Base64.getDecoder().decode(enc)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, raw, 0, 12))
        String(cipher.doFinal(raw, 12, raw.size - 12))
    } catch (e: Exception) {
        throw BadRequestException("朗读引擎的 API Key 无法解密（服务器密钥可能已变更），请重新填写")
    }

    private fun checkText(text: String): String {
        val t = text.trim()
        if (t.isEmpty()) throw BadRequestException("没有要朗读的文字")
        if (t.length > MAX_TEXT) throw BadRequestException("单次朗读的文字过长")
        return t
    }

    internal fun requireImportPermission(user: UserPrincipal) {
        if (!sourceService.canAddSource(user)) throw ForbiddenException("没有导入朗读引擎的权限（与添加书源的权限相同）")
    }

    /** 导入 App 导出的 httpTTS（数组或单个对象）；同名的覆盖 */
    suspend fun import(user: UserPrincipal, text: String): ImportResult {
        requireImportPermission(user)
        val t = text.trim()
        val list = when {
            t.startsWith("[") -> GSON.fromJsonArray<HttpTTS>(t).getOrNull()
            t.startsWith("{") -> GSON.fromJsonObject<HttpTTS>(t).getOrNull()?.let { listOf(it) }
            else -> null
        } ?: throw BadRequestException("格式不正确，请粘贴阅读 App 导出的朗读引擎 JSON")
        val valid = list.filter { it.name.isNotBlank() && it.url.isNotBlank() }
        if (valid.isEmpty()) throw BadRequestException("没有有效的朗读引擎（需要 name 和 url）")
        var added = 0
        var updated = 0
        dbQuery {
            val existing = TtsEngines.selectAll().where { TtsEngines.userId eq user.id }
                .associateBy { it[TtsEngines.name] }
            var order = existing.size
            valid.forEach { tts ->
                val name = tts.name.take(255)
                val old = existing[name]
                if (old != null) {
                    val oldId = old[TtsEngines.id].value
                    TtsEngines.update({ TtsEngines.id eq oldId }) { it[json] = GSON.toJson(tts.copy(id = oldId)) }
                    if ((storedEngine(old[TtsEngines.json]) as? StoredTtsEngine.Http)?.engine?.jsLib != tts.jsLib) {
                        clearJsLibAfterCommit(HttpTTS::class.java, oldId)
                    }
                    updated++
                } else {
                    val id = TtsEngines.insertAndGetId {
                        it[userId] = user.id
                        it[TtsEngines.name] = name
                        it[json] = "{}"
                        it[TtsEngines.order] = order++
                        it[createdAt] = System.currentTimeMillis()
                    }.value
                    TtsEngines.update({ TtsEngines.id eq id }) { it[json] = GSON.toJson(tts.copy(id = id)) }
                    added++
                }
            }
        }
        return ImportResult(added, updated)
    }

    suspend fun delete(user: UserPrincipal, id: Long) {
        val n = dbQuery { TtsEngines.deleteWhere { (TtsEngines.id eq id) and (TtsEngines.userId eq user.id) } }
        if (n == 0) throw NotFoundException("朗读引擎不存在")
        com.script.ScriptBindings.removeSharedGlobalStatesBySource(HttpTTS::class.java, id)
        parsed.remove(id)
    }

    /** 自己的引擎的完整内容（编辑用） */
    suspend fun get(user: UserPrincipal, id: Long): HttpTTS {
        val row = dbQuery {
            TtsEngines.selectAll().where { (TtsEngines.id eq id) and (TtsEngines.userId eq user.id) }.firstOrNull()
        }?.takeIf { providerOf(it[TtsEngines.json]) == null } ?: throw NotFoundException("朗读引擎不存在")
        return parse(id, row[TtsEngines.json])
    }

    /** 新建（[id] 为空）或修改自己的引擎；同一用户的引擎不能重名（导入时按名称覆盖） */
    suspend fun save(user: UserPrincipal, id: Long?, tts: HttpTTS): HttpTTS {
        if (!sourceService.canAddSource(user)) throw ForbiddenException("没有编辑朗读引擎的权限（与添加书源的权限相同）")
        val name = tts.name.trim().take(255)
        if (name.isEmpty()) throw BadRequestException("请填写名称")
        if (tts.url.isBlank()) throw BadRequestException("请填写 url")
        tts.contentType?.takeIf { it.isNotBlank() }?.let {
            runCatching { it.toRegex() }.onFailure { throw BadRequestException("Content-Type 不是有效的正则表达式") }
        }
        val savedId = dbQuery {
            val sameName = TtsEngines.selectAll()
                .where { (TtsEngines.userId eq user.id) and (TtsEngines.name eq name) }
                .any { it[TtsEngines.id].value != id }
            if (sameName) throw BadRequestException("已有同名的朗读引擎")
            if (id != null) {
                val previous = TtsEngines.selectAll().where { (TtsEngines.id eq id) and (TtsEngines.userId eq user.id) }
                    .firstOrNull()?.let { (storedEngine(it[TtsEngines.json]) as? StoredTtsEngine.Http)?.engine?.jsLib }
                val n = TtsEngines.update({ (TtsEngines.id eq id) and (TtsEngines.userId eq user.id) }) {
                    it[TtsEngines.name] = name
                    it[json] = GSON.toJson(tts.copy(id = id, name = name, lastUpdateTime = System.currentTimeMillis()))
                }
                if (n == 0) throw NotFoundException("朗读引擎不存在")
                if (previous != tts.jsLib) clearJsLibAfterCommit(HttpTTS::class.java, id)
                id
            } else {
                val order = TtsEngines.selectAll().where { TtsEngines.userId eq user.id }.count().toInt()
                val newId = TtsEngines.insertAndGetId {
                    it[userId] = user.id
                    it[TtsEngines.name] = name
                    it[json] = "{}"
                    it[TtsEngines.order] = order
                    it[createdAt] = System.currentTimeMillis()
                }.value
                TtsEngines.update({ TtsEngines.id eq newId }) {
                    it[json] = GSON.toJson(tts.copy(id = newId, name = name, lastUpdateTime = System.currentTimeMillis()))
                }
                newId
            }
        }
        parsed.remove(savedId)
        return get(user, savedId)
    }

    /** 导出自己导入的引擎（App 可以导入）；云服务商引擎只能在本服务器使用，不导出 */
    suspend fun export(user: UserPrincipal): List<HttpTTS> = dbQuery {
        TtsEngines.selectAll().where { TtsEngines.userId eq user.id }
            .orderBy(TtsEngines.order to SortOrder.ASC)
            .filter { providerOf(it[TtsEngines.json]) == null }
            .map { parse(it[TtsEngines.id].value, it[TtsEngines.json]) }
    }

    /**
     * 合成一段语音。[speed] 与 App 相同：10 为正常语速（界面上的 1.0 倍）。
     * 与 App 相同的检查：返回 JSON / 文本，或与引擎的 contentType 正则不匹配时视为出错，把返回内容作为错误信息。
     */
    suspend fun speak(user: UserPrincipal, id: Long, text: String, speed: Int): SpeechAudio {
        val json = usableJson(user, id)
        return when (val engine = storedEngine(json)) {
            is StoredTtsEngine.Http -> synthesize(user, engine.engine.copy(id = id), text, speed)
            is StoredTtsEngine.Provider -> SpeechAudio(ProviderTts.synthesize(engine.config.copy(apiKey = decrypt(engine.config.apiKey)), checkText(text), speed, engine.kind), "audio/mpeg")
        }
    }

    suspend fun requireUsable(user: UserPrincipal, id: Long?) { if (id != null) usableJson(user, id) }

    // Each part is capped at MAX_AUDIO. Paused or paced playback can drain it at its own rate.
    fun stream(user: UserPrincipal, id: Long?, text: String, voice: String, speed: Int): kotlinx.coroutines.flow.Flow<ByteArray> = kotlinx.coroutines.flow.channelFlow {
        val checked = checkText(text)
        var total = 0L
        suspend fun forward(bytes: ByteArray) {
            total += bytes.size
            if (total > MAX_AUDIO) throw NoStackTraceException("朗读引擎返回的音频过大")
            send(bytes)
        }
        try {
            if (id == null) {
                kotlinx.coroutines.withTimeout(synthesisTimeoutMs) {
                    EdgeTts.synthesizeStream(checked, voice.ifBlank { EdgeTts.DEFAULT_VOICE }, speed).collect { forward(it) }
                }
            } else when (val engine = storedEngine(usableJson(user, id))) {
                is StoredTtsEngine.Http -> synthesize(user, engine.engine.copy(id = id), checked, speed, ::forward)
                is StoredTtsEngine.Provider -> ProviderTts.stream(engine.config.copy(apiKey = decrypt(engine.config.apiKey)), checked, speed).collect { forward(it) }
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            // Close with the synthesis error so already queued audio can still be delivered.
            channel.close(SpeechUpstreamTimeout())
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            channel.close(e)
        }
    }.buffer(Channel.UNLIMITED)

    /** 用还没保存的引擎试听（编辑页）：规则在服务器上执行，需要添加书源的权限 */
    suspend fun test(user: UserPrincipal, tts: HttpTTS, text: String, speed: Int): SpeechAudio {
        if (!sourceService.canAddSource(user)) throw ForbiddenException("没有编辑朗读引擎的权限（与添加书源的权限相同）")
        if (tts.url.isBlank()) throw BadRequestException("请填写 url")
        // id 为负数：不与已保存的引擎共用 Cookie 等数据
        return synthesize(user, tts.copy(id = -1), text, speed)
    }

    private suspend fun synthesize(user: UserPrincipal, tts: HttpTTS, text: String, speed: Int, emit: (suspend (ByteArray) -> Unit)? = null): SpeechAudio {
        val speakText = checkText(text)
        // 朗读时不应弹出书源网页
        val ctx = EngineContext(user.id).apply { suppressUi = true }
        return runEngine(user.id, synthesisTimeoutMs, ctx = ctx) {
            val analyzeUrl = AnalyzeUrl(
                tts.url,
                speakText = speakText,
                speakSpeed = speed.coerceIn(1, 50),
                source = tts,
                readTimeout = 60_000L,
                coroutineContext = coroutineContext,
            )
            var upstream: okhttp3.Call? = null
            val original = analyzeUrl.getResponseAwait { upstream = it }
            kotlinx.coroutines.coroutineScope {
                val closer = launch(kotlinx.coroutines.Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    try { kotlinx.coroutines.awaitCancellation() } finally { upstream?.cancel() }
                }
                try {
                    original.use {
                        val response = tts.loginCheckJs?.takeIf { it.isNotBlank() }
                            ?.let { js -> analyzeUrl.evalJS(js, original) as? Response } ?: original
                        if (response.body === original.body) readAudio(response, tts, emit)
                        else response.use { readAudio(it, tts, emit) }
                    }
                } catch (e: Exception) {
                    // A cancelled call can unblock a body read with IOException.
                    currentCoroutineContext().ensureActive()
                    throw e
                } finally { closer.cancel() }
            }
        }
    }

    private suspend fun readAudio(res: Response, tts: HttpTTS, emit: (suspend (ByteArray) -> Unit)?): SpeechAudio {
        val type = res.header("Content-Type")?.substringBefore(";")?.trim().orEmpty()
        fun fail(prefix: String): Nothing = throw NoStackTraceException(prefix + res.body.string().take(300))
        if (!res.isSuccessful) fail("朗读引擎返回错误（${res.code}）：")
        if (type == "application/json" || type.startsWith("text/")) fail("朗读引擎返回错误：")
        val ct = tts.contentType
        if (!ct.isNullOrBlank() && type.isNotEmpty() && !type.matches(ct.toRegex())) fail("朗读引擎返回错误：")
        if (res.body.contentLength() > MAX_AUDIO) throw NoStackTraceException("朗读引擎返回的音频过大")
        val input = res.body.byteStream()
        if (emit != null) {
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > MAX_AUDIO) throw NoStackTraceException("朗读引擎返回的音频过大")
                emit(buffer.copyOf(count))
            }
            if (total == 0L) throw NoStackTraceException("朗读引擎没有返回音频")
            return SpeechAudio(ByteArray(0), type)
        }
        val bytes = input.readNBytes((MAX_AUDIO + 1).toInt())
        if (bytes.size > MAX_AUDIO) throw NoStackTraceException("朗读引擎返回的音频过大")
        if (bytes.isEmpty()) throw NoStackTraceException("朗读引擎没有返回音频")
        return SpeechAudio(bytes, type.takeIf { it.startsWith("audio/") || it.startsWith("video/") } ?: "audio/mpeg")
    }
}
