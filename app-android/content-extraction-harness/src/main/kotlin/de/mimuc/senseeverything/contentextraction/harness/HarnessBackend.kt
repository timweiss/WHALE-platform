package de.mimuc.senseeverything.contentextraction.harness

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import de.mimuc.senseeverything.contentextraction.RunawayLoopDetector
import de.mimuc.senseeverything.contentextraction.sanitizeForLiteRtJni
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

data class BackendResult(
    val request: JsonElement,
    val response: JsonElement?,
    val rawText: String?,
    val parsed: JsonObject?,
    val error: String?,
    val latencySeconds: Double,
    val promptTokens: Int?,
    val completionTokens: Int?,
    val cached: Boolean = false
)

interface HarnessBackend : AutoCloseable {
    val cacheNamespace: String
    val describeConfig: JsonObject
    fun generate(prompt: String, schemaJson: String): BackendResult
}

private val harnessJson = Json { ignoreUnknownKeys = true }

private fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

internal fun parseJsonObject(raw: String?): Pair<JsonObject?, String?> {
    if (raw == null) return null to null
    return try {
        harnessJson.parseToJsonElement(raw).jsonObject to null
    } catch (e: Exception) {
        null to "unparseable response: ${e.javaClass.simpleName}: ${e.message}"
    }
}

@Serializable
private data class CacheEntry(
    val request: JsonElement,
    val response: JsonElement?,
    val rawText: String?,
    val error: String?,
    val latencySeconds: Double,
    val promptTokens: Int?,
    val completionTokens: Int?
)

/** Disk cache matching infer.py's semantics: caches completed calls by SHA-256 of namespace+prompt+schema. */
class CachedBackend(
    private val delegate: HarnessBackend,
    private val cacheDir: File?
) : HarnessBackend {
    override val cacheNamespace: String get() = delegate.cacheNamespace
    override val describeConfig: JsonObject get() = delegate.describeConfig

    override fun generate(prompt: String, schemaJson: String): BackendResult {
        if (cacheDir == null) return delegate.generate(prompt, schemaJson)
        val key = sha256Hex("$cacheNamespace\n$schemaJson\n$prompt")
        val file = File(cacheDir, "$key.json")
        if (file.exists()) {
            val hit = harnessJson.decodeFromString<CacheEntry>(file.readText())
            val (parsed, parseErr) = parseJsonObject(hit.rawText)
            return BackendResult(
                request = hit.request,
                response = hit.response,
                rawText = hit.rawText,
                parsed = parsed,
                error = hit.error ?: parseErr,
                latencySeconds = hit.latencySeconds,
                promptTokens = hit.promptTokens,
                completionTokens = hit.completionTokens,
                cached = true
            )
        }
        val res = delegate.generate(prompt, schemaJson)
        // Do not cache transport errors where no response was received
        if (res.response != null || res.rawText != null) {
            cacheDir.mkdirs()
            val entry = CacheEntry(
                request = res.request,
                response = res.response,
                rawText = res.rawText,
                error = res.error,
                latencySeconds = res.latencySeconds,
                promptTokens = res.promptTokens,
                completionTokens = res.completionTokens
            )
            val tmp = File(file.path + ".tmp")
            tmp.writeText(harnessJson.encodeToString(entry))
            tmp.renameTo(file)
        }
        return res
    }

    override fun close() = delegate.close()
}

/**
 * HTTP backend for Ollama (`/api/chat` with `think: false`) and OpenAI-compatible servers
 * (LM Studio, vLLM, etc.), with custom PEM CA trust support.
 */
class HttpChatBackend(
    private val api: String, // "ollama" or "openai"
    private val baseUrl: String,
    private val model: String,
    private val numCtx: Int = 8192,
    private val maxTokens: Int = 2048,
    private val think: Boolean = false,
    private val caFile: File? = null,
    private val apiKey: String? = null,
    timeoutSeconds: Long = 600
) : HarnessBackend {

    private val client: OkHttpClient = buildClient(caFile, timeoutSeconds)

    override val cacheNamespace: String =
        "http|$api|$baseUrl|$model|ctx=$numCtx|max=$maxTokens|think=$think"

    override val describeConfig: JsonObject = buildJsonObject {
        put("api", api)
        put("base_url", baseUrl)
        put("model", model)
        put("num_ctx", numCtx)
        put("max_tokens", maxTokens)
        put("think", think)
    }

    override fun generate(prompt: String, schemaJson: String): BackendResult {
        val schemaEl = harnessJson.parseToJsonElement(schemaJson)
        val (url, body) = if (api == "ollama") {
            "${baseUrl.trimEnd('/')}/api/chat" to buildJsonObject {
                put("model", model)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", prompt)
                    })
                })
                put("stream", false)
                put("format", schemaEl)
                put("think", think)
                put("options", buildJsonObject {
                    put("temperature", 0)
                    put("num_ctx", numCtx)
                    put("num_predict", maxTokens)
                })
            }
        } else {
            "${baseUrl.trimEnd('/')}/chat/completions" to buildJsonObject {
                put("model", model)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", prompt)
                    })
                })
                put("temperature", 0)
                put("max_tokens", maxTokens)
                put("response_format", buildJsonObject {
                    put("type", "json_schema")
                    put("json_schema", buildJsonObject {
                        put("name", "items")
                        put("strict", true)
                        put("schema", schemaEl)
                    })
                })
            }
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (!apiKey.isNullOrBlank()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        val t0 = System.nanoTime()
        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val latency = (System.nanoTime() - t0) / 1e9
                val respText = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return BackendResult(
                        request = body,
                        response = null,
                        rawText = null,
                        parsed = null,
                        error = "HTTP ${resp.code}: ${respText.take(500)}",
                        latencySeconds = latency,
                        promptTokens = null,
                        completionTokens = null
                    )
                }
                val respObj = harnessJson.parseToJsonElement(respText).jsonObject
                val (content, finishReason, ptok, ctok) = unpack(respObj)
                val (parsed, parseErr) = parseJsonObject(content)
                var err = parseErr
                if (finishReason == "length") {
                    err = listOfNotNull(err, "truncated: hit the token limit").joinToString("; ")
                }
                BackendResult(
                    request = body,
                    response = respObj,
                    rawText = content,
                    parsed = parsed,
                    error = err,
                    latencySeconds = latency,
                    promptTokens = ptok,
                    completionTokens = ctok
                )
            }
        } catch (e: Exception) {
            BackendResult(
                request = body,
                response = null,
                rawText = null,
                parsed = null,
                error = "${e.javaClass.simpleName}: ${e.message}",
                latencySeconds = (System.nanoTime() - t0) / 1e9,
                promptTokens = null,
                completionTokens = null
            )
        }
    }

    private data class Unpacked(
        val content: String?,
        val finishReason: String?,
        val promptTokens: Int?,
        val completionTokens: Int?
    )

    private fun unpack(resp: JsonObject): Unpacked {
        return if (api == "ollama") {
            val content = resp["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            val finish = resp["done_reason"]?.jsonPrimitive?.contentOrNull
            val ptok = resp["prompt_eval_count"]?.jsonPrimitive?.intOrNull
            val ctok = resp["eval_count"]?.jsonPrimitive?.intOrNull
            Unpacked(content, finish, ptok, ctok)
        } else {
            val choice = resp["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            val content = choice?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            val finish = choice?.get("finish_reason")?.jsonPrimitive?.contentOrNull
            val usage = resp["usage"]?.jsonObject
            val ptok = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull
            val ctok = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull
            Unpacked(content, finish, ptok, ctok)
        }
    }

    override fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private companion object {
        fun buildClient(caFile: File?, timeoutSeconds: Long): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
            if (caFile != null) {
                require(caFile.isFile) { "CA file not found: ${caFile.path}" }
                val cf = CertificateFactory.getInstance("X.509")
                val customCerts = caFile.inputStream().use { cf.generateCertificates(it) }
                // Merge JVM default truststore + custom PEM CA so redirects to public CAs also verify
                val defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(null as KeyStore?)
                }
                val defaultTm = defaultTmf.trustManagers.filterIsInstance<X509TrustManager>().first()
                val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
                defaultTm.acceptedIssuers.forEachIndexed { i, cert -> ks.setCertificateEntry("sys-$i", cert) }
                customCerts.forEachIndexed { i, cert -> ks.setCertificateEntry("ca-$i", cert) }
                val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
                val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
                val sslContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
                builder.sslSocketFactory(sslContext.socketFactory, trustManager)
            }
            return builder.build()
        }
    }
}

/**
 * Local LiteRT-LM JVM backend (`litertlm-jvm:0.20.0`) using the exact same generation settings,
 * streaming callback, and [RunawayLoopDetector] as Android's `LiteRtExtractionEngine`.
 */
@OptIn(ExperimentalApi::class)
class LiteRtJvmBackend(
    private val modelFile: File,
    device: String = "auto",
    private val maxNumTokens: Int = 8192,
    private val maxOutputTokens: Int = 2048,
    cacheDir: File? = null
) : HarnessBackend {

    private val engine: Engine
    val activeBackend: String

    init {
        require(modelFile.isFile) { "Model file not found: ${modelFile.path}" }
        ExperimentalFlags.enableBenchmark = true
        val candidates = when (device.lowercase()) {
            "gpu" -> listOf("gpu" to Backend.GPU())
            "cpu" -> listOf("cpu" to Backend.CPU())
            else -> listOf("gpu" to Backend.GPU(), "cpu" to Backend.CPU())
        }
        val errors = mutableListOf<String>()
        var opened: Pair<Engine, String>? = null
        for ((name, backend) in candidates) {
            var e: Engine? = null
            try {
                e = Engine(
                    EngineConfig(
                        modelPath = modelFile.path,
                        backend = backend,
                        maxNumTokens = maxNumTokens,
                        cacheDir = cacheDir?.path
                    )
                )
                e.initialize()
                opened = e to name
                break
            } catch (t: Throwable) {
                runCatching { e?.close() }
                errors += "$name: ${t.javaClass.simpleName}: ${t.message}"
            }
        }
        val (eng, name) = opened ?: error("Could not open LiteRT-LM engine: ${errors.joinToString("; ")}")
        engine = eng
        activeBackend = name
    }

    override val cacheNamespace: String =
        "litertlm-jvm-0.20.0|$activeBackend|${modelFile.name}|size=${modelFile.length()}|ctx=$maxNumTokens|max=$maxOutputTokens"

    override val describeConfig: JsonObject = buildJsonObject {
        put("runtime", "litert-lm 0.20.0 (jvm)")
        put("backend", activeBackend)
        put("model_file", modelFile.name)
        put("max_num_tokens", maxNumTokens)
        put("max_output_tokens", maxOutputTokens)
    }

    override fun generate(prompt: String, schemaJson: String): BackendResult {
        val reqObj = buildJsonObject {
            put("prompt", prompt)
            put("schema", harnessJson.parseToJsonElement(schemaJson))
        }
        val t0 = System.nanoTime()
        return try {
            val conv = engine.createConversation(
                ConversationConfig(
                    samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
                    maxOutputToken = maxOutputTokens,
                    thinkingConfig = ThinkingConfig(enableThinking = false),
                    enableResponseFormat = true
                )
            )
            conv.use { c ->
                val buffer = StringBuilder()
                val detector = RunawayLoopDetector()
                val done = CountDownLatch(1)
                var callbackErr: Throwable? = null
                var loopReason: String? = null
                c.sendMessageAsync(
                    sanitizeForLiteRtJni(prompt),
                    object : MessageCallback {
                        override fun onMessage(message: Message) {
                            val chunk = message.contents.contents
                                .filterIsInstance<Content.Text>()
                                .joinToString("") { it.text }
                            val abort = synchronized(buffer) {
                                buffer.append(chunk)
                                val r = if (loopReason == null) detector.feedReason(chunk) else null
                                if (r != null) {
                                    loopReason = r
                                    true
                                } else {
                                    false
                                }
                            }
                            if (abort) runCatching { c.cancelProcess() }
                        }

                        override fun onDone() {
                            done.countDown()
                        }

                        override fun onError(throwable: Throwable) {
                            callbackErr = throwable
                            done.countDown()
                        }
                    },
                    responseFormat = ResponseFormat.json(schemaJson)
                )
                done.await()
                val text = synchronized(buffer) { buffer.toString() }
                val latency = (System.nanoTime() - t0) / 1e9
                val bench = runCatching { c.getBenchmarkInfo() }.getOrNull()
                val ptok = bench?.lastPrefillTokenCount
                val ctok = bench?.lastDecodeTokenCount
                val respObj = buildJsonObject {
                    put("raw_output", text)
                    if (ptok != null) put("prefill_tokens", ptok)
                    if (ctok != null) put("decode_tokens", ctok)
                }
                val abort = synchronized(buffer) { loopReason }
                val err = callbackErr
                val (parsed, parseErr) = if (abort == null && err == null) parseJsonObject(text) else null to null
                val finalErr = abort ?: err?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: parseErr
                BackendResult(
                    request = reqObj,
                    response = respObj,
                    rawText = text.ifEmpty { null },
                    parsed = parsed,
                    error = finalErr,
                    latencySeconds = latency,
                    promptTokens = ptok,
                    completionTokens = ctok
                )
            }
        } catch (e: Exception) {
            BackendResult(
                request = reqObj,
                response = null,
                rawText = null,
                parsed = null,
                error = "${e.javaClass.simpleName}: ${e.message}",
                latencySeconds = (System.nanoTime() - t0) / 1e9,
                promptTokens = null,
                completionTokens = null
            )
        }
    }

    override fun close() {
        engine.close()
    }
}
