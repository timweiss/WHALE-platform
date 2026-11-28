package de.mimuc.senseeverything.contentextraction

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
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
import java.io.File
import java.util.concurrent.CountDownLatch

/** One model call; [rawOutput] null when it failed. Token counts and speeds come from LiteRT-LM. */
class EngineCall(
    val rawOutput: String?,
    val error: String?,
    val wallMs: Long,
    val prefillTokens: Int? = null,
    val decodeTokens: Int? = null,
    val prefillTokensPerSecond: Double? = null,
    val decodeTokensPerSecond: Double? = null,
    val timeToFirstTokenSeconds: Double? = null,
    /** true when answered via a cloned prefilled-prefix conversation instead of a fresh full prompt */
    val prefixCached: Boolean = false
)

interface ExtractionEngine : AutoCloseable {
    /** "gpu" or "cpu" */
    val backend: String

    /** One user message, answered under [RESPONSE_SCHEMA_JSON]. Blocking. */
    fun generate(prompt: String): EngineCall

    /**
     * Same call split into a reusable static [prefix] (rules + format + app hints) and the
     * per-segment [userMessage]. Implementations that support KV-cache cloning prefill [prefix]
     * once and clone it per call; others fall back to [generate] with the combined prompt.
     */
    fun generate(prefix: String, userMessage: String): EngineCall = generate("$prefix\n$userMessage")

    /** Non-null if prefix caching failed on this device/backend and the engine fell back to full prompts. */
    val prefixCacheError: String? get() = null

    /** Ends a running [generate] early; from any thread. */
    fun cancel()
}

sealed interface EngineOpening {
    class Opened(val engine: ExtractionEngine, val initMs: Long, val gpuError: String?) : EngineOpening

    class Failed(val errors: List<String>) : EngineOpening
}

/**
 * LiteRT-LM with the harness's generation settings: greedy (temperature 0), no thinking (the harness
 * ran Ollama with think: false), JSON-schema constrained output, 8192 tokens of context and at most
 * 2048 output tokens. A fresh conversation per call by default, as every harness call is a single
 * user message.
 *
 * Shared prefix caching via [Conversation.clone] is kept behind [enablePrefixCache] (off by default):
 * in LiteRT-LM 0.20.0, sibling clones from the same prefilled source are not fully independent
 * (upstream Issue #2991), which triggered 4096-token runaway decodes from clone #2 onward on
 * Mali-G68 OpenCL, and `clone()` itself took 5–12 s per call.
 */
@OptIn(ExperimentalApi::class)
class LiteRtExtractionEngine private constructor(
    private val engine: Engine,
    override val backend: String,
    private val enablePrefixCache: Boolean
) : ExtractionEngine {

    companion object {
        const val RUNTIME = "litert-lm 0.20.0"
        const val MAX_NUM_TOKENS = 8192
        const val MAX_OUTPUT_TOKENS = 2048

        /**
         * Same schema as [RESPONSE_SCHEMA_JSON] plus `"additionalProperties": false` on the root
         * and item objects (leaving `additional_metadata` open). Without it, LiteRT-LM's LLGuidance
         * grammar allows a comma after `"items": [...]`, after which `}` is forbidden and greedy
         * decoding can lock into an infinite `\n    ` whitespace loop until [MAX_OUTPUT_TOKENS].
         */
        internal const val STRICT_RESPONSE_SCHEMA_JSON =
            """{"type": "object", "properties": {"items": {"type": "array", "items": {"type": "object", "properties": {"content_type": {"type": "string", "enum": ["post", "video", "reel", "story", "story_tray_profile", "profile", "suggested_profile", "comment", "chat_message", "other"]}, "username": {"type": ["string", "null"]}, "display_name": {"type": ["string", "null"]}, "caption": {"type": ["string", "null"]}, "caption_truncated": {"type": "boolean"}, "is_advertisement": {"type": "boolean"}, "like_count": {"type": ["integer", "null"]}, "comment_count": {"type": ["integer", "null"]}, "share_count": {"type": ["integer", "null"]}, "bookmark_count": {"type": ["integer", "null"]}, "post_date": {"type": ["string", "null"]}, "incomplete": {"type": "boolean"}, "additional_metadata": {"type": "object"}}, "required": ["content_type", "username", "display_name", "caption", "caption_truncated", "is_advertisement", "like_count", "comment_count", "share_count", "bookmark_count", "post_date", "incomplete", "additional_metadata"], "additionalProperties": false}}}, "required": ["items"], "additionalProperties": false}"""

        /** GPU first, CPU if the GPU engine can't be created; null cacheDir keeps LiteRT-LM's default. */
        fun open(modelFile: File, cacheDir: File?, enablePrefixCache: Boolean = false): EngineOpening {
            // read when an engine is created
            ExperimentalFlags.enableBenchmark = true
            val errors = mutableListOf<String>()
            for ((name, backend) in listOf("gpu" to Backend.GPU(), "cpu" to Backend.CPU())) {
                val start = System.nanoTime()
                var engine: Engine? = null
                try {
                    engine = Engine(
                        EngineConfig(
                            modelPath = modelFile.path,
                            backend = backend,
                            maxNumTokens = MAX_NUM_TOKENS,
                            cacheDir = cacheDir?.path
                        )
                    )
                    engine.initialize()
                    return EngineOpening.Opened(
                        LiteRtExtractionEngine(engine, name, enablePrefixCache),
                        initMs = (System.nanoTime() - start) / 1_000_000,
                        gpuError = errors.firstOrNull()
                    )
                } catch (e: Exception) {
                    runCatching { engine?.close() }
                    errors += "$name: ${e.javaClass.simpleName}: ${e.message}"
                } catch (e: LinkageError) {
                    // UnsatisfiedLinkError: a native library is missing for this backend or device
                    runCatching { engine?.close() }
                    errors += "$name: ${e.javaClass.simpleName}: ${e.message}"
                }
            }
            return EngineOpening.Failed(errors)
        }
    }

    @Volatile
    private var current: Conversation? = null

    @Volatile
    private var cancelled = false

    // At most one prefilled prefix conversation is held at a time to bound KV-cache RAM.
    private var cachedPrefixKey: String? = null
    private var cachedPrefix: Conversation? = null
    private var prefixCacheDisabled = !enablePrefixCache

    @Volatile
    override var prefixCacheError: String? = null
        private set

    override fun generate(prefix: String, userMessage: String): EngineCall {
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        if (cancelled) return EngineCall(rawOutput = null, error = "cancelled", wallMs = elapsed())
        if (!enablePrefixCache || prefix.isEmpty() || prefixCacheDisabled) {
            return generate(if (prefix.isEmpty()) userMessage else "$prefix\n$userMessage")
        }

        val cloned = try {
            val base = ensurePrefixConversation(prefix)
                ?: return EngineCall(rawOutput = null, error = "cancelled", wallMs = elapsed())
            base.clone()
        } catch (e: Exception) {
            if (cancelled) return EngineCall(rawOutput = null, error = "cancelled", wallMs = elapsed())
            // Prefix prefill or KV-cache cloning unsupported on this backend/device: fall back cleanly.
            prefixCacheError = "${e.javaClass.simpleName}: ${e.message}"
            prefixCacheDisabled = true
            clearPrefixCache()
            return generate("$prefix\n$userMessage")
        }

        return runOnConversation(cloned, userMessage, start, prefixCached = true)
    }

    override fun generate(prompt: String): EngineCall {
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        if (cancelled) return EngineCall(rawOutput = null, error = "cancelled", wallMs = elapsed())
        val conversation = try {
            engine.createConversation(baseConversationConfig())
        } catch (e: Exception) {
            return EngineCall(rawOutput = null, error = "${e.javaClass.simpleName}: ${e.message}", wallMs = elapsed())
        }
        return runOnConversation(conversation, prompt, start, prefixCached = false)
    }

    private fun baseConversationConfig(systemInstruction: Contents? = null, prefillPreface: Boolean = false) =
        ConversationConfig(
            systemInstruction = systemInstruction,
            samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
            prefillPrefaceOnInit = prefillPreface,
            maxOutputToken = MAX_OUTPUT_TOKENS,
            thinkingConfig = ThinkingConfig(enableThinking = false),
            enableResponseFormat = true
        )

    private fun ensurePrefixConversation(prefix: String): Conversation? {
        if (cachedPrefix != null && cachedPrefixKey == prefix) return cachedPrefix
        clearPrefixCache()
        if (cancelled) return null
        val conv = engine.createConversation(
            baseConversationConfig(systemInstruction = Contents.of(prefix), prefillPreface = true)
        )
        if (cancelled) {
            runCatching { conv.close() }
            return null
        }
        cachedPrefix = conv
        cachedPrefixKey = prefix
        return conv
    }

    private fun runOnConversation(
        conversation: Conversation,
        messageText: String,
        startNano: Long,
        prefixCached: Boolean
    ): EngineCall {
        fun elapsed() = (System.nanoTime() - startNano) / 1_000_000
        return try {
            conversation.use { conv ->
                current = conv
                if (cancelled) {
                    runCatching { conv.cancelProcess() }
                    return EngineCall(rawOutput = null, error = "cancelled", wallMs = elapsed(), prefixCached = prefixCached)
                }
                val buffer = StringBuilder()
                val loopDetector = RunawayLoopDetector()
                val done = CountDownLatch(1)
                var callbackError: Throwable? = null
                var runawayReason: String? = null
                conv.sendMessageAsync(
                    messageText,
                    object : MessageCallback {
                        override fun onMessage(message: Message) {
                            val chunk = message.contents.contents
                                .filterIsInstance<Content.Text>()
                                .joinToString("") { it.text }
                            val shouldAbort = synchronized(buffer) {
                                buffer.append(chunk)
                                if (runawayReason == null && loopDetector.feed(chunk)) {
                                    runawayReason = "runaway whitespace loop (>${RunawayLoopDetector.DEFAULT_MAX_WHITESPACE} consecutive whitespace chars)"
                                    true
                                } else {
                                    false
                                }
                            }
                            if (shouldAbort) {
                                runCatching { conv.cancelProcess() }
                            }
                        }

                        override fun onDone() {
                            done.countDown()
                        }

                        override fun onError(throwable: Throwable) {
                            callbackError = throwable
                            done.countDown()
                        }
                    },
                    responseFormat = ResponseFormat.json(STRICT_RESPONSE_SCHEMA_JSON)
                )
                done.await()
                val text = synchronized(buffer) { buffer.toString() }
                val wallMs = elapsed()
                val bench = runCatching { conv.getBenchmarkInfo() }.getOrNull()
                val abortReason = synchronized(buffer) { runawayReason }
                val err = callbackError
                when {
                    abortReason != null -> EngineCall(
                        rawOutput = text.ifEmpty { null },
                        error = abortReason,
                        wallMs = wallMs,
                        prefillTokens = bench?.lastPrefillTokenCount,
                        decodeTokens = bench?.lastDecodeTokenCount,
                        prefillTokensPerSecond = bench?.lastPrefillTokensPerSecond,
                        decodeTokensPerSecond = bench?.lastDecodeTokensPerSecond,
                        timeToFirstTokenSeconds = bench?.timeToFirstTokenInSecond,
                        prefixCached = prefixCached
                    )
                    cancelled -> EngineCall(
                        rawOutput = null,
                        error = "cancelled",
                        wallMs = wallMs,
                        prefixCached = prefixCached
                    )
                    err != null -> EngineCall(
                        rawOutput = text.ifEmpty { null },
                        error = "${err.javaClass.simpleName}: ${err.message}",
                        wallMs = wallMs,
                        prefillTokens = bench?.lastPrefillTokenCount,
                        decodeTokens = bench?.lastDecodeTokenCount,
                        prefillTokensPerSecond = bench?.lastPrefillTokensPerSecond,
                        decodeTokensPerSecond = bench?.lastDecodeTokensPerSecond,
                        timeToFirstTokenSeconds = bench?.timeToFirstTokenInSecond,
                        prefixCached = prefixCached
                    )
                    else -> EngineCall(
                        rawOutput = text,
                        error = null,
                        wallMs = wallMs,
                        prefillTokens = bench?.lastPrefillTokenCount,
                        decodeTokens = bench?.lastDecodeTokenCount,
                        prefillTokensPerSecond = bench?.lastPrefillTokensPerSecond,
                        decodeTokensPerSecond = bench?.lastDecodeTokensPerSecond,
                        timeToFirstTokenSeconds = bench?.timeToFirstTokenInSecond,
                        prefixCached = prefixCached
                    )
                }
            }
        } catch (e: Exception) {
            EngineCall(
                rawOutput = null,
                error = "${e.javaClass.simpleName}: ${e.message}",
                wallMs = elapsed(),
                prefixCached = prefixCached
            )
        } finally {
            current = null
        }
    }

    private fun clearPrefixCache() {
        runCatching { cachedPrefix?.close() }
        cachedPrefix = null
        cachedPrefixKey = null
    }

    override fun cancel() {
        cancelled = true
        runCatching { current?.cancelProcess() }
    }

    override fun close() {
        clearPrefixCache()
        engine.close()
    }
}

/**
 * Detects greedy constrained-decoding whitespace loops (e.g. endless `\n    `) during streaming so
 * the call can be aborted in seconds instead of burning the entire [LiteRtExtractionEngine.MAX_OUTPUT_TOKENS]
 * budget.
 */
internal class RunawayLoopDetector(
    private val maxConsecutiveWhitespace: Int = DEFAULT_MAX_WHITESPACE
) {
    companion object {
        const val DEFAULT_MAX_WHITESPACE = 80
    }

    private var consecutiveWhitespace = 0

    /** Returns true once a runaway whitespace run reaches [maxConsecutiveWhitespace] characters. */
    fun feed(chunk: String): Boolean {
        for (ch in chunk) {
            if (ch.isWhitespace()) {
                consecutiveWhitespace++
                if (consecutiveWhitespace >= maxConsecutiveWhitespace) return true
            } else {
                consecutiveWhitespace = 0
            }
        }
        return false
    }
}
