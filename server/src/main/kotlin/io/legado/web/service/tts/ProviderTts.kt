package io.legado.web.service.tts

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.exception.NoStackTraceException
import io.legado.app.utils.GSON
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 云服务商的语音合成接口（移植自 github.com/Hamster-Prime/legado-tts-server），服务器直接调用，不需要额外部署服务。
 * 地址固定为各服务商的官方接口，所以不经过书源用的网络防护。
 */
object ProviderTts {

    /** 引擎类型；[voices] 为常用音色（也可以填写其他音色 ID） */
    enum class Provider(val label: String, val defaultVoice: String, val voices: List<Pair<String, String>>) {
        doubao(
            "火山引擎（豆包）", "zh_female_cancan_uranus_bigtts",
            listOf(
                "zh_female_cancan_uranus_bigtts" to "知性灿灿 2.0",
                "zh_female_shuangkuaisisi_uranus_bigtts" to "爽快思思 2.0",
                "zh_female_tiexinnvsheng_uranus_bigtts" to "贴心女声 2.0",
                "zh_female_jitangmei_uranus_bigtts" to "鸡汤妹妹 2.0",
                "zh_female_mengyatou_uranus_bigtts" to "萌丫头 2.0",
                "zh_male_shaonianzixin_uranus_bigtts" to "少年梓辛 2.0",
                "zh_male_wennuanahu_uranus_bigtts" to "温暖阿虎 2.0",
                "zh_male_cixingjieshuonan_uranus_bigtts" to "磁性解说男声 2.0",
                "zh_male_xuanyijieshuo_uranus_bigtts" to "悬疑解说 2.0",
                "zh_male_baqiqingshu_uranus_bigtts" to "霸气青叔 2.0",
                "zh_female_shaoergushi_uranus_bigtts" to "少儿故事 2.0",
                "zh_female_tuanzi_uranus_bigtts" to "团子 2.0",
                "zh_female_vv_uranus_bigtts" to "Vivi 2.0",
                "zh_female_xiaohe_uranus_bigtts" to "小何 2.0",
                "zh_male_m191_uranus_bigtts" to "云舟 2.0",
                "zh_male_taocheng_uranus_bigtts" to "小天 2.0",
                "zh_male_liufei_uranus_bigtts" to "刘飞 2.0",
                "zh_female_sophie_uranus_bigtts" to "魅力苏菲 2.0",
                "zh_female_qingxinnvsheng_uranus_bigtts" to "清新女声 2.0",
                "zh_female_sajiaoxuemei_uranus_bigtts" to "撒娇学妹 2.0",
                "zh_female_tianmeixiaoyuan_uranus_bigtts" to "甜美小源 2.0",
                "zh_female_tianmeitaozi_uranus_bigtts" to "甜美桃子 2.0",
                "zh_female_linjianvhai_uranus_bigtts" to "邻家女孩 2.0",
                "zh_male_ruyayichen_uranus_bigtts" to "儒雅逸辰 2.0",
                "zh_female_wenroumama_uranus_bigtts" to "温柔妈妈 2.0",
                "zh_male_jieshuoxiaoming_uranus_bigtts" to "解说小明 2.0",
                "zh_male_shenyeboke_uranus_bigtts" to "深夜播客 2.0",
            ),
        ),
        tencent(
            "腾讯云", "501002",
            listOf(
                "501002" to "智菊 - 阅读女声",
                "501000" to "智斌 - 阅读男声",
                "501001" to "智兰 - 资讯女声",
                "501003" to "智宇 - 阅读男声",
                "601009" to "爱小芊 - 多情感女声",
                "601008" to "爱小豪 - 多情感男声",
                "601010" to "爱小娇 - 多情感女声",
                "501004" to "月华",
                "501005" to "飞镜",
                "501006" to "千嶂",
                "501007" to "浅草",
                "501008" to "WeJames",
                "501009" to "WeWinny",
                "601011" to "爱小川",
                "601012" to "爱小璟",
                "601013" to "爱小伊",
                "601014" to "爱小简",
                "402000" to "云晓芙",
                "402001" to "云小团",
                "402002" to "云大围",
                "403000" to "云小朵",
                "403001" to "云小和",
                "403002" to "云小帅",
                "403003" to "云小天",
                "403004" to "云大川",
                "403005" to "云雅琴",
                "403006" to "YunMia",
                "403007" to "YunLeo",
                "603000" to "懂事少年",
                "603001" to "潇湘妹妹",
                "603002" to "软萌心心",
                "603003" to "随和老李",
                "603004" to "温柔小柠",
                "603005" to "知心大林",
                "603006" to "沉稳青叔",
                "603007" to "邻家女孩",
            ),
        ),
        xiaomi(
            "小米 MiMo", "mimo_default",
            listOf("mimo_default" to "MiMo 默认语音") + listOf("冰糖", "茉莉", "苏打", "白桦", "Mia", "Chloe", "Milo", "Dean").map { it to it },
        ),
        fishaudio(
            "Fish Audio", "",
            listOf("" to "默认音色"),
        ),
        azure("Azure Speech", "zh-CN-XiaoxiaoNeural", emptyList()),
    }

    /**
     * 保存在朗读引擎里的配置。[apiKey]：火山引擎、小米、Fish Audio 的 API Key；腾讯云为 SecretKey，[secretId] 为 SecretId。
     * Fish Audio 的 [voice] 为声音模型的 Reference ID，留空使用默认音色。
     */
    data class Config(
        val provider: String = "",
        val voice: String = "",
        val apiKey: String = "",
        val secretId: String = "",
        val region: String = "",
        val model: String = "",
    )

    private val JSON = "application/json; charset=utf-8".toMediaType()
    private const val MAX_AUDIO = 10 * 1024 * 1024
    private const val MAX_WIRE = MAX_AUDIO * 2
    private const val MAX_RECORD = MAX_WIRE.toLong()
    val fishModels = listOf("s2.1-pro-free", "s2.1-pro", "s2-pro", "s1", "drama-3")
    private val client by lazy {
        EdgeTts.client.newBuilder().followRedirects(false).followSslRedirects(false)
            .callTimeout(90, java.util.concurrent.TimeUnit.SECONDS).build()
    }

    private suspend fun request(req: Request, calls: Call.Factory = client, read: (Response) -> ByteArray): ByteArray = suspendCancellableCoroutine { continuation ->
        val call = calls.newCall(req)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) { continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val audio = response.use { res ->
                        val limit = if (res.isSuccessful) MAX_WIRE else 1200
                        val bytes = res.body.byteStream().readNBytes(limit + 1)
                        if (res.isSuccessful && bytes.size > limit) throw NoStackTraceException("朗读服务返回的响应过大")
                        res.newBuilder().body(bytes.copyOf(minOf(bytes.size, limit)).toResponseBody(res.body.contentType())).build().use(read)
                    }
                    if (audio.size > MAX_AUDIO) throw NoStackTraceException("朗读服务返回的音频过大")
                    continuation.resume(audio)
                } catch (e: Exception) { continuation.resumeWithException(e) }
            }
        })
    }

    private fun decode(data: String): ByteArray {
        if (data.length.toLong() > (MAX_AUDIO.toLong() + 2) / 3 * 4) throw NoStackTraceException("朗读服务返回的音频过大")
        return Base64.getDecoder().decode(data).also {
            if (it.size > MAX_AUDIO) throw NoStackTraceException("朗读服务返回的音频过大")
        }
    }
    private val voiceIdRe = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
    private val regionRe = Regex("^[a-z]{2}-[a-z]+(-[a-z0-9]+)?$")

    fun provider(name: String): Provider =
        Provider.entries.firstOrNull { it.name == name } ?: throw NoStackTraceException("不支持的朗读服务：$name")

    /** 保存前检查，返回整理后的配置 */
    fun validate(c: Config): Config {
        val p = provider(c.provider)
        val voice = c.voice.trim().ifEmpty { p.defaultVoice }
        if (p == Provider.xiaomi) {
            if (p.voices.none { it.first == voice }) throw NoStackTraceException("不支持的 MiMo 音色")
        } else if (voice.isNotEmpty() && !voiceIdRe.matches(voice)) throw NoStackTraceException("音色 ID 格式不正确")
        if (p == Provider.tencent && voice.toLongOrNull() == null) throw NoStackTraceException("腾讯云的音色 ID（VoiceType）应为数字")
        val region = c.region.trim().ifEmpty { "ap-guangzhou" }
        if (p == Provider.tencent && !regionRe.matches(region)) throw NoStackTraceException("地域格式不正确，例如 ap-guangzhou")
        if (p == Provider.azure && !Regex("^[a-z][a-z0-9]{1,39}$").matches(c.region.trim())) throw NoStackTraceException("请填写 Azure 地域，例如 eastus")
        val model = when (p) {
            Provider.fishaudio -> c.model.trim().ifEmpty { fishModels.first() }.also {
                if (it !in fishModels) throw NoStackTraceException("不支持的 Fish Audio 模型")
            }
            Provider.xiaomi -> "mimo-v2.5-tts"
            else -> ""
        }
        return c.copy(
            voice = voice,
            apiKey = c.apiKey.trim(),
            secretId = if (p == Provider.tencent) c.secretId.trim() else "",
            region = when (p) { Provider.tencent -> region; Provider.azure -> c.region.trim(); else -> "" },
            model = model,
        )
    }

    /** 合成 MP3。[speed] 与阅读相同：10 为正常语速 */
    fun stream(c: Config, text: String, speed: Int): Flow<ByteArray> = channelFlow {
        val config = validate(c)
        val pct = (speed.coerceIn(1, 50) - 10) * 10
        when (provider(c.provider)) {
            Provider.doubao -> doubao(config, text, pct.coerceIn(-50, 100), client) { send(it) }
            Provider.fishaudio, Provider.azure -> {
                val request = if (c.provider == "azure") ProviderVoiceDiscovery.azureRequest(config, text, pct)
                    else fishRequest(config, text, (speed / 10.0).coerceIn(0.5, 2.0))
                TtsHttpStream.read(request) { res ->
                    if (!res.isSuccessful) throw NoStackTraceException("朗读服务返回错误（${res.code}）")
                    val input = res.body.byteStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_AUDIO) throw NoStackTraceException("朗读服务返回的音频过大")
                        send(buffer.copyOf(count))
                    }
                }
            }
            Provider.tencent, Provider.xiaomi -> send(synthesize(config, text, speed))
        }
    }.buffer(2)

    suspend fun synthesize(c: Config, text: String, speed: Int, p: Provider = provider(c.provider)): ByteArray =
        synthesize(c, text, speed, p, client)

    internal suspend fun synthesize(
        c: Config,
        text: String,
        speed: Int,
        p: Provider = provider(c.provider),
        calls: Call.Factory,
    ): ByteArray {
        val config = validate(c)
        if (config.apiKey.isEmpty() || (p == Provider.tencent && config.secretId.isEmpty())) {
            throw NoStackTraceException("${p.label}：没有填写 API Key")
        }
        // 与 legado-tts-server 相同的换算：正常为 0，每 1 倍 = 100%
        val pct = (speed.coerceIn(1, 50) - 10) * 10
        return withContext(Dispatchers.IO) {
            when (p) {
                Provider.doubao -> doubao(config, text, pct.coerceIn(-50, 100), calls)
                Provider.tencent -> {
                    // 腾讯云单次最多 150 个汉字
                    val out = ByteArrayOutputStream()
                    chunks(text, 150).forEach {
                        val bytes = tencent(config, it, (pct / 50.0).coerceIn(-2.0, 6.0), calls)
                        if (out.size() + bytes.size > MAX_AUDIO) throw NoStackTraceException("腾讯云返回的音频过大")
                        out.write(bytes)
                    }
                    out.toByteArray()
                }
                Provider.xiaomi -> xiaomi(config, text, (1.0 + pct / 100.0).coerceIn(0.2, 3.0), calls)
                Provider.fishaudio -> fishAudio(config, text, (1.0 + pct / 100.0).coerceIn(0.5, 2.0), calls)
                Provider.azure -> request(ProviderVoiceDiscovery.azureRequest(config, text, pct), calls) { res ->
                    if (!res.isSuccessful) throw NoStackTraceException("Azure Speech 返回错误（${res.code}）")
                    if (res.header("Content-Type").orEmpty().let { it.startsWith("text/") || it.startsWith("application/json") }) throw NoStackTraceException("Azure Speech 没有返回音频")
                    res.body.bytes()
                }
            }.also { if (it.isEmpty()) throw NoStackTraceException("${p.label}没有返回音频") }
        }
    }

    // ───────────── 火山引擎 v3 单向流式 HTTP 接口 ─────────────

    private suspend fun doubao(
        c: Config,
        text: String,
        speechRate: Int,
        calls: Call.Factory,
        emit: (suspend (ByteArray) -> Unit)? = null,
    ): ByteArray {
        val body = JsonObject().apply {
            add("req_params", JsonObject().apply {
                addProperty("text", text)
                addProperty("speaker", c.voice)
                add("audio_params", JsonObject().apply {
                    addProperty("format", "mp3")
                    addProperty("sample_rate", 24000)
                    addProperty("speech_rate", speechRate)
                })
            })
        }
        val req = Request.Builder().url("https://openspeech.bytedance.com/api/v3/tts/unidirectional")
            .header("X-Api-Key", c.apiKey)
            .header("X-Api-Resource-Id", "seed-tts-2.0")
            .header("X-Api-Request-Id", UUID.randomUUID().toString())
            .post(body.toString().toRequestBody(JSON))
            .build()
        val out = ByteArrayOutputStream()
        TtsHttpStream.read(req, calls) { res ->
            if (!res.isSuccessful) throw NoStackTraceException("火山引擎返回错误（${res.code}）：${res.body.byteStream().readNBytes(1200).toString(Charsets.UTF_8).take(300)}")
            var total = 0
            var completed = false
            val reader = res.body.source()
            while (true) {
                if (reader.exhausted()) break
                val newline = reader.indexOf('\n'.code.toByte(), 0, MAX_RECORD + 1)
                if (newline == -1L && reader.buffer.size > MAX_RECORD) throw NoStackTraceException("朗读服务返回的记录过大")
                val line = reader.readUtf8Line() ?: break
                if (line.isBlank()) continue
                val event = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()
                    ?: throw NoStackTraceException("火山引擎返回的内容无法识别")
                val code = event.get("code")?.asInt ?: 0
                if (code == 20000000) {
                    completed = true
                    break
                }
                if (code != 0) throw NoStackTraceException("火山引擎错误 $code：${event.get("message")?.asString.orEmpty()}")
                event.get("data")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }?.let {
                    val bytes = decode(it)
                    total += bytes.size
                    if (total > MAX_AUDIO) throw NoStackTraceException("火山引擎返回的音频过大")
                    if (emit == null) out.write(bytes) else emit(bytes)
                }
            }
            if (!completed) throw NoStackTraceException("火山引擎的响应没有正常结束")
        }
        return out.toByteArray()
    }

    // ───────────── 腾讯云 TextToVoice（TC3-HMAC-SHA256 签名） ─────────────

    private suspend fun tencent(c: Config, text: String, speed: Double, calls: Call.Factory): ByteArray {
        val host = "tts.tencentcloudapi.com"
        val action = "TextToVoice"
        val payload = JsonObject().apply {
            addProperty("Text", text)
            addProperty("SessionId", UUID.randomUUID().toString())
            addProperty("VoiceType", c.voice.toLong())
            addProperty("Codec", "mp3")
            addProperty("SampleRate", 16000)
            addProperty("Speed", speed)
        }.toString()
        val ts = System.currentTimeMillis() / 1000
        val auth = tencentAuthorization(c.secretId, c.apiKey, host, action, payload, ts)
        val req = Request.Builder().url("https://$host")
            .header("Authorization", auth)
            .header("X-TC-Action", action)
            .header("X-TC-Timestamp", ts.toString())
            .header("X-TC-Version", "2019-08-23")
            .header("X-TC-Region", c.region)
            .post(payload.toRequestBody(JSON))
            .build()
        return request(req, calls) { res ->
            val body = res.body.string()
            val r = runCatching { JsonParser.parseString(body).asJsonObject.getAsJsonObject("Response") }.getOrNull()
                ?: throw NoStackTraceException("腾讯云返回错误（${res.code}）：${body.take(300)}")
            r.get("Audio")?.asString?.let { return@request decode(it) }
            val err = r.getAsJsonObject("Error")
            throw NoStackTraceException("腾讯云错误：${err?.get("Message")?.asString ?: body.take(300)}")
        }
    }

    /** 腾讯云 API 3.0 签名；请求头中的 Content-Type 必须与签名时相同 */
    internal fun tencentAuthorization(secretId: String, secretKey: String, host: String, action: String, payload: String, ts: Long): String {
        val algo = "TC3-HMAC-SHA256"
        val date = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC).format(Instant.ofEpochSecond(ts))
        val signedHeaders = "content-type;host;x-tc-action"
        val canonical = "POST\n/\n\ncontent-type:${JSON}\nhost:$host\nx-tc-action:${action.lowercase()}\n\n$signedHeaders\n${sha256Hex(payload)}"
        val scope = "$date/tts/tc3_request"
        val toSign = "$algo\n$ts\n$scope\n${sha256Hex(canonical)}"
        val kDate = hmac("TC3$secretKey".toByteArray(), date)
        val kService = hmac(kDate, "tts")
        val kSigning = hmac(kService, "tc3_request")
        val signature = hmac(kSigning, toSign).joinToString("") { "%02x".format(it) }
        return "$algo Credential=$secretId/$scope, SignedHeaders=$signedHeaders, Signature=$signature"
    }

    // ───────────── 小米 MiMo（OpenAI 兼容的 chat/completions，返回 base64 音频） ─────────────

    internal fun xiaomiRequest(c: Config, text: String, ratio: Double): Request {
        val style = when {
            kotlin.math.abs(ratio - 1.0) < 0.05 -> "<style>语速适中 吐字清晰 节奏稳定</style>"
            ratio >= 1.8 -> "<style>语速很快 节奏紧凑</style>"
            ratio >= 1.4 -> "<style>语速偏快 表达流畅</style>"
            ratio > 1.0 -> "<style>语速稍快 自然流畅</style>"
            ratio <= 0.5 -> "<style>语速很慢 咬字清晰</style>"
            ratio <= 0.8 -> "<style>语速偏慢 语气舒缓</style>"
            else -> "<style>语速稍慢 清晰稳重</style>"
        }
        val body = mapOf(
            "model" to "mimo-v2.5-tts",
            "messages" to listOf(
                mapOf("role" to "user", "content" to style),
                mapOf("role" to "assistant", "content" to text),
            ),
            "audio" to mapOf("format" to "mp3", "voice" to c.voice),
        )
        return Request.Builder().url("https://api.xiaomimimo.com/v1/chat/completions")
            .header("api-key", c.apiKey)
            .post(GSON.toJson(body).toRequestBody(JSON))
            .build()
    }

    private suspend fun xiaomi(c: Config, text: String, ratio: Double, calls: Call.Factory): ByteArray {
        return request(xiaomiRequest(c, text, ratio), calls) { res ->
            val text2 = res.body.string()
            if (!res.isSuccessful) throw NoStackTraceException("小米 MiMo 返回错误（${res.code}）：${text2.take(300)}")
            val data = runCatching {
                JsonParser.parseString(text2).asJsonObject.getAsJsonArray("choices")[0].asJsonObject
                    .getAsJsonObject("message").getAsJsonObject("audio").get("data").asString
            }.getOrNull() ?: throw NoStackTraceException("小米 MiMo 返回错误：${text2.take(300)}")
            decode(data)
        }
    }

    // ───────────── Fish Audio ─────────────

    internal fun fishRequest(c: Config, text: String, speed: Double): Request {
        val body = JsonObject().apply {
            addProperty("text", text)
            addProperty("format", "mp3")
            // 不带 reference_id 时使用默认音色
            if (c.voice.isNotEmpty()) addProperty("reference_id", c.voice)
            add("prosody", JsonObject().apply { addProperty("speed", speed) })
        }
        return Request.Builder().url("https://api.fish.audio/v1/tts")
            .header("Authorization", "Bearer ${c.apiKey}")
            .header("model", c.model)
            .post(body.toString().toRequestBody(JSON))
            .build()
    }

    private suspend fun fishAudio(c: Config, text: String, speed: Double, calls: Call.Factory): ByteArray {
        return request(fishRequest(c, text, speed), calls) { res ->
            if (!res.isSuccessful) throw NoStackTraceException("Fish Audio 返回错误（${res.code}）：${res.body.byteStream().readNBytes(1200).toString(Charsets.UTF_8).take(300)}")
            val type = res.header("Content-Type").orEmpty()
            if (type.startsWith("application/json") || type.startsWith("text/")) {
                throw NoStackTraceException("Fish Audio 返回错误：${res.body.byteStream().readNBytes(1200).toString(Charsets.UTF_8).take(300)}")
            }
            val bytes = res.body.byteStream().use { it.readNBytes(MAX_AUDIO + 1) }
            if (bytes.size > MAX_AUDIO) throw NoStackTraceException("Fish Audio 返回的音频过大")
            bytes
        }
    }

    internal suspend fun discovery(req: Request): String = request(req) { res ->
        if (!res.isSuccessful) throw NoStackTraceException("读取音色列表失败（${res.code}）")
        res.body.bytes()
    }.toString(Charsets.UTF_8)

    /** 按句末标点、逗号切成不超过 [max] 字的段 */
    internal fun chunks(text: String, max: Int): List<String> {
        if (text.length <= max) return listOf(text)
        val out = mutableListOf<String>()
        var rest = text
        while (rest.length > max) {
            val window = rest.substring(0, max)
            var cut = window.indexOfLast { it in "。！？!?；;…\n" } + 1
            if (cut < max / 3) cut = window.indexOfLast { it in "，,、：: " } + 1
            if (cut < max / 3) cut = max
            if (Character.isHighSurrogate(rest[cut - 1])) cut--
            rest.substring(0, cut).takeIf { it.isNotBlank() }?.let(out::add)
            rest = rest.substring(cut)
        }
        if (rest.isNotBlank()) out.add(rest)
        return out
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun hmac(key: ByteArray, msg: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(msg.toByteArray())
}
