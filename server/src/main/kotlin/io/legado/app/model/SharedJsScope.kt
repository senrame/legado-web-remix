package io.legado.app.model

import io.legado.app.utils.LruCache
import com.google.gson.reflect.TypeToken
import com.script.CompiledScript
import com.script.ScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.BaseSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.http.newCallStrResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.source.storedJsLibSourceId
import io.legado.app.utils.GSON
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isJsonObject
import kotlinx.coroutines.runBlocking
import org.htmlunit.corejs.javascript.BaseFunction
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.VarScope
import java.lang.ref.WeakReference
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

object SharedJsScope {

    private const val CRYPTO_JS_ASSET = "scripts/cryptojs.min.js"
    private const val SECURE_RANDOM_BINDING = "__legadoSecureRandomInt"

    @Volatile
    private var cryptoJsText: String? = null
    private val cryptoTextLock = Any()

    @Volatile
    private var cryptoJsScript: CompiledScript? = null
    private val cryptoCompileLock = Any()

    private val cryptoScopeMap = LruCache<CryptoScopeKey, WeakReference<ScriptBindings>>(16)
    private val cryptoScopeLock = Any()
    private val cryptoScopeCreationLocks =
        ConcurrentHashMap<CryptoScopeKey, ScopeCreationLock>()
    private val secureRandom by lazy { SecureRandom() }

    private fun loadCryptoJs(): String? {
        cryptoJsText?.let { return it }
        synchronized(cryptoTextLock) {
            cryptoJsText?.let { return it }
            return try {
                (SharedJsScope::class.java.classLoader.getResourceAsStream(CRYPTO_JS_ASSET)
                    ?: error("$CRYPTO_JS_ASSET not found")).bufferedReader().use { reader ->
                    reader.readText().also { cryptoJsText = it }
                }
            } catch (error: Exception) {
                val message = "加载CryptoJS失败: ${error.message}"
                runCatching {
                    Debug.log(message)
                    AppLog.putDebug(message, error)
                }
                null
            }
        }
    }

    fun getCryptoScope(owner: Any, coroutineContext: CoroutineContext?): ScriptBindings? {
        val cryptoJs = getCompiledCryptoJs() ?: return null
        val context = EngineContext.current
        if (context == null) return createCryptoScope(cryptoJs, coroutineContext)
        val account = context.userId.takeIf { it > 0 && (owner as? BaseSource)?.storedJsLibSourceId() != null }
        val key = CryptoScopeKey(owner, Thread.currentThread(), account ?: context)
        getCachedCryptoScope(key)?.let { return it }
        val creationLock = acquireScopeCreationLock(cryptoScopeCreationLocks, key)
        try {
            return synchronized(creationLock.monitor) {
                getCachedCryptoScope(key) ?: createCryptoScope(cryptoJs, coroutineContext).also { scope ->
                    synchronized(cryptoScopeLock) {
                        cryptoScopeMap.put(key, WeakReference(scope))
                    }
                }
            }
        } finally {
            releaseScopeCreationLock(cryptoScopeCreationLocks, key, creationLock)
        }
    }

    private fun createCryptoScope(script: CompiledScript, coroutineContext: CoroutineContext?): ScriptBindings =
        createScope().also { scope ->
            evaluateCryptoJs(script, scope, coroutineContext)
            preventExtensions(scope)
        }

    internal fun installCryptoJs(
        scope: ScriptBindings,
        coroutineContext: CoroutineContext?,
    ): Boolean {
        val cryptoJs = getCompiledCryptoJs() ?: return false
        evaluateCryptoJs(cryptoJs, scope, coroutineContext)
        return true
    }

    internal fun createLibraryScope(jsLib: String, coroutineContext: CoroutineContext?): ScriptBindings =
        createScope().also { scope ->
            installCryptoJs(scope, coroutineContext)
            evaluateJsLib(jsLib, scope, coroutineContext)
            preventExtensions(scope)
        }

    private fun <K : Any> acquireScopeCreationLock(
        locks: ConcurrentHashMap<K, ScopeCreationLock>,
        key: K,
    ): ScopeCreationLock {
        return synchronized(locks) {
            locks.getOrPut(key) { ScopeCreationLock() }
                .also { it.users++ }
        }
    }

    private fun <K : Any> releaseScopeCreationLock(
        locks: ConcurrentHashMap<K, ScopeCreationLock>,
        key: K,
        creationLock: ScopeCreationLock,
    ) {
        synchronized(locks) {
            creationLock.users--
            if (creationLock.users == 0 && locks[key] === creationLock) {
                locks.remove(key)
            }
        }
    }

    private fun getCachedCryptoScope(key: CryptoScopeKey): ScriptBindings? {
        return synchronized(cryptoScopeLock) {
            val reference = cryptoScopeMap[key] ?: return@synchronized null
            reference.get() ?: run {
                cryptoScopeMap.remove(key)
                null
            }
        }
    }

    private fun getCompiledCryptoJs(): CompiledScript? {
        cryptoJsScript?.let { return it }
        val cryptoJs = loadCryptoJs() ?: return null
        synchronized(cryptoCompileLock) {
            cryptoJsScript?.let { return it }
            return RhinoScriptEngine.compile(cryptoJs).also { cryptoJsScript = it }
        }
    }

    private fun createScope(): ScriptBindings {
        return RhinoScriptEngine.getRuntimeScope(ScriptBindings())
    }

    private fun evaluateCryptoJs(
        cryptoJs: CompiledScript,
        scope: ScriptBindings,
        coroutineContext: CoroutineContext?,
    ) {
        cryptoJs.eval(scope, coroutineContext)
        val secureRandomFunction = object : BaseFunction() {
            override fun call(
                cx: Context,
                callScope: VarScope,
                thisObj: Scriptable,
                args: Array<Any>,
            ): Any = secureRandom.nextInt().toDouble()
        }.apply {
            parentScope = scope
            prototype = ScriptableObject.getFunctionPrototype(scope)
        }
        ScriptableObject.putProperty(scope, SECURE_RANDOM_BINDING, secureRandomFunction)
        try {
            RhinoScriptEngine.eval(SECURE_RANDOM_PATCH, scope, coroutineContext)
        } finally {
            scope.delete(SECURE_RANDOM_BINDING)
        }
    }

    private fun evaluateJsLib(
        jsLib: String,
        scope: ScriptBindings,
        coroutineContext: CoroutineContext?,
    ) {
        val jsMap = parseJsLibMap(jsLib)
        if (jsMap != null) {
            jsMap.values.forEach { value ->
                if (value.isAbsUrl()) {
                    val js = runBlocking(EngineContext.current ?: EmptyCoroutineContext) {
                        okHttpClient.newCallStrResponse { url(value) }.body
                    } ?: throw NoStackTraceException("下载jsLib-${value}失败")
                    RhinoScriptEngine.eval(js, scope, coroutineContext)
                }
            }
        } else {
            RhinoScriptEngine.eval(jsLib, scope, coroutineContext)
        }
    }

    private fun parseJsLibMap(jsLib: String): Map<String, String>? {
        if (!jsLib.isJsonObject()) return null
        return runCatching {
            GSON.fromJson<Map<String, String>>(
                jsLib,
                TypeToken.getParameterized(
                    Map::class.java,
                    String::class.java,
                    String::class.java,
                ).type,
            )
        }.getOrNull()
    }

    private fun preventExtensions(scope: ScriptBindings) {
        scope.globalThis.preventExtensions()
    }

    private class CryptoScopeKey(
        private val owner: Any,
        private val thread: Thread,
        private val account: Any,
    ) {
        private val identityHash =
            31 * System.identityHashCode(owner) + System.identityHashCode(thread)

        override fun hashCode(): Int = 31 * identityHash + account.hashCode()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            return other is CryptoScopeKey &&
                identityHash == other.identityHash &&
                owner === other.owner &&
                thread === other.thread &&
                account == other.account
        }
    }

    private class ScopeCreationLock {
        val monitor = Any()
        var users = 0
    }

    private const val SECURE_RANDOM_PATCH = """
        CryptoJS.lib.WordArray.random = (function(nextInt) {
            return function(nBytes) {
                var words = [];
                for (var i = 0; i < nBytes; i += 4) {
                    words.push(nextInt());
                }
                return CryptoJS.lib.WordArray.create(words, nBytes);
            };
        })(__legadoSecureRandomInt);
    """
}
