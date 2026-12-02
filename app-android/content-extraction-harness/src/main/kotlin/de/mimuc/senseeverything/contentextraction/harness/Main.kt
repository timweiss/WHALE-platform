package de.mimuc.senseeverything.contentextraction.harness

import de.mimuc.senseeverything.contentextraction.Params
import de.mimuc.senseeverything.contentextraction.RULES_VERSION
import de.mimuc.senseeverything.contentextraction.STRICT_RESPONSE_SCHEMA_JSON
import de.mimuc.senseeverything.contentextraction.cleanupItem
import de.mimuc.senseeverything.contentextraction.normalizeItem
import de.mimuc.senseeverything.contentextraction.planCall
import de.mimuc.senseeverything.contentextraction.rawNodesFromJsonArray
import de.mimuc.senseeverything.contentextraction.toTree
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant

private val prettyJson = Json { prettyPrint = true }
private val compactJson = Json

private data class ScreenInput(
    val snapshotId: String,
    val appPackage: String,
    val timestamp: Long,
    val nodes: JsonArray
)

private fun loadHints(apps: Set<String>, hintsDir: File?): Map<String, String?> =
    apps.associateWith { app ->
        hintsDir?.let { File(it, "$app.txt") }?.takeIf { it.isFile }?.readText()?.trim()?.ifEmpty { null }
    }

private fun loadScreens(screensDir: File, filterIds: Set<String>?): List<ScreenInput> {
    require(screensDir.isDirectory) { "Screens directory not found: ${screensDir.path}" }
    return screensDir.listFiles { f -> f.extension == "json" }
        .orEmpty()
        .sortedBy { it.name }
        .map { f ->
            val obj = compactJson.parseToJsonElement(f.readText()).jsonObject
            ScreenInput(
                snapshotId = obj.getValue("snapshot_id").jsonPrimitive.content,
                appPackage = obj.getValue("app_package").jsonPrimitive.content,
                timestamp = obj["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L,
                nodes = obj.getValue("nodes").jsonArray
            )
        }
        .filter { filterIds == null || it.snapshotId in filterIds }
        .let { list ->
            if (list.any { it.timestamp > 0L }) list.sortedWith(compareBy<ScreenInput> { it.timestamp }.thenBy { it.snapshotId })
            else list
        }
}

private fun parseArgs(args: Array<String>): Map<String, String> {
    val out = linkedMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (!a.startsWith("--")) error("Unexpected argument: $a")
        val eq = a.indexOf('=')
        if (eq > 0) {
            out[a.substring(2, eq)] = a.substring(eq + 1)
            i++
        } else if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
            out[a.substring(2)] = args[i + 1]
            i += 2
        } else {
            out[a.substring(2)] = "true"
            i++
        }
    }
    return out
}

private fun printUsage() {
    println(
        """
        Kotlin content-extraction harness (shared :content-extraction-core v2-xml + LiteRT-LM JVM / Ollama / OpenAI)

        Required:
          --screens-dir <dir>       Directory of exported <snapshot_id>.json screens
          --runs-dir <dir>          Output root (e.g. derived/.../content-extraction-runs)

        Optional hints:
          --hints-dir <dir>         Optional directory of plain-text <package>.txt per-package hints

        Backend (choose one, or --dry-run):
          --dry-run                 Inspect prompt sizes and call counts without calling any LLM
          --backend litertlm        Local LiteRT-LM JVM (0.20.0)
            --model-file <path>     Path to .litertlm file
            --device auto|gpu|cpu   Default: auto
            --litert-cache-dir <d>  Optional LiteRT shader/cache dir
          --models-json <path> --model-name <name> [--repo-root <repo-root>]
          --backend ollama|openai   Manual HTTP config: --base-url, --model, [--ca-file], [--api-key-env]

        Options:
          --run-model-name <name>   Subdirectory under --runs-dir (default: model name)
          --tag <tag>               Tag suffix for run dir (default: kt -> v2-xml__<tag>)
          --ids <id1,id2,...>       Optional subset of snapshot IDs
          --max-num-tokens <n>      Context size (default: 8192)
          --max-output-tokens <n>   Max output tokens (default: 2048)
          --dedupe                  Enable lossless exact whole-screen dedupe during the run
          --no-cache                Disable disk response cache (_cache_kt)
        """.trimIndent()
    )
}

private fun buildBackend(opts: Map<String, String>, runsDir: File): Pair<HarnessBackend, String> {
    val maxCtx = opts["max-num-tokens"]?.toInt() ?: 8192
    val maxOut = opts["max-output-tokens"]?.toInt() ?: 2048
    val cacheDir = if (opts["no-cache"] == "true") null else File(runsDir, "_cache_kt")

    val modelsJsonPath = opts["models-json"]
    val rawBackend: Pair<HarnessBackend, String> = if (modelsJsonPath != null) {
        val modelName = opts["model-name"] ?: error("--models-json requires --model-name")
        val modelsFile = File(modelsJsonPath)
        val repoRoot = opts["repo-root"]?.let(::File) ?: modelsFile.parentFile?.parentFile?.parentFile?.parentFile
        val allModels = compactJson.parseToJsonElement(modelsFile.readText()).jsonObject
        val cfg = allModels[modelName]?.jsonObject
            ?: error("Unknown model '$modelName' in $modelsJsonPath; known: ${allModels.keys.sorted()}")
        val api = cfg["api"]?.jsonPrimitive?.contentOrNull ?: "openai"
        val baseUrl = cfg.getValue("base_url").jsonPrimitive.content
        val modelId = cfg.getValue("model").jsonPrimitive.content
        val think = cfg["think"]?.jsonPrimitive?.booleanOrNull ?: false
        val numCtx = opts["max-num-tokens"]?.toInt() ?: cfg["num_ctx"]?.jsonPrimitive?.intOrNull ?: maxCtx
        val maxTok = opts["max-output-tokens"]?.toInt() ?: cfg["max_tokens"]?.jsonPrimitive?.intOrNull ?: maxOut
        val caFile = cfg["ca_file"]?.jsonPrimitive?.contentOrNull?.let { rel ->
            if (File(rel).isAbsolute) File(rel) else File(repoRoot, rel)
        }
        val apiKey = cfg["api_key_env"]?.jsonPrimitive?.contentOrNull?.let { System.getenv(it) }
        HttpChatBackend(api, baseUrl, modelId, numCtx, maxTok, think, caFile, apiKey) to modelName
    } else {
        when (val b = opts["backend"]?.lowercase() ?: error("Specify --backend litertlm|ollama|openai, --models-json, or --dry-run")) {
            "litertlm" -> {
                val modelFile = File(opts["model-file"] ?: error("--backend litertlm requires --model-file"))
                val device = opts["device"] ?: "auto"
                val cache = opts["litert-cache-dir"]?.let(::File)
                val eng = LiteRtJvmBackend(modelFile, device, maxCtx, maxOut, cache)
                eng to "gemma-4-e2b-litert-${eng.activeBackend}"
            }
            "ollama", "openai" -> {
                val baseUrl = opts["base-url"] ?: error("--backend $b requires --base-url")
                val modelId = opts["model"] ?: error("--backend $b requires --model")
                val caFile = opts["ca-file"]?.let(::File)
                val apiKey = opts["api-key-env"]?.let { System.getenv(it) }
                HttpChatBackend(b, baseUrl, modelId, maxCtx, maxOut, think = false, caFile = caFile, apiKey = apiKey) to
                        modelId.replace('/', '-').replace(':', '-')
            }
            else -> error("Unknown backend: $b")
        }
    }

    val runModelName = opts["run-model-name"] ?: rawBackend.second
    return CachedBackend(rawBackend.first, cacheDir) to runModelName
}

fun main(args: Array<String>) {
    if (args.isEmpty() || "--help" in args || "-h" in args) {
        printUsage()
        return
    }
    val opts = parseArgs(args)
    val screensDir = File(opts["screens-dir"] ?: error("--screens-dir is required"))
    val hintsDir = opts["hints-dir"]?.let(::File)
    val filterIds = opts["ids"]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
    val screens = loadScreens(screensDir, filterIds)
    val p = Params()
    val apps = screens.map { it.appPackage }.toSet()
    val hints = loadHints(apps, hintsDir)

    if (opts["dry-run"] == "true") {
        var totalCalls = 0
        var totalChars = 0L
        for (s in screens) {
            val call = planCall(toTree(rawNodesFromJsonArray(s.nodes)), s.appPackage, hints[s.appPackage], p)
            if (call != null) {
                totalCalls++
                totalChars += call.prompt.length
            }
        }
        val avgChars = if (totalCalls > 0) totalChars / totalCalls else 0
        val estTok = (avgChars / 3.4).toLong()
        println("Dry run ($RULES_VERSION) across ${screens.size} screens (${apps.sorted().joinToString()})")
        println("  calls=$totalCalls, avg_chars=$avgChars, est_ptok=$estTok, schema_chars=${STRICT_RESPONSE_SCHEMA_JSON.length}")
        return
    }

    val runsDir = File(opts["runs-dir"] ?: error("--runs-dir is required"))
    val tag = opts["tag"] ?: "kt"
    val useDedupe = opts["dedupe"] == "true"
    val (backend, modelName) = buildBackend(opts, runsDir)

    backend.use { eng ->
        val runDirName = "${RULES_VERSION}__$tag"
        val runDir = File(runsDir, "$modelName/$runDirName").apply { mkdirs() }
        val predictions = linkedMapOf<String, JsonElement>()
        val promptHashes = linkedSetOf<String>()
        val dedupeCache = linkedMapOf<String, List<JsonObject>>()

        var totalCalls = 0
        var totalCached = 0
        var totalDeduped = 0
        var totalErrors = 0
        var totalLatency = 0.0
        var totalPromptTokens = 0
        var totalCompletionTokens = 0

        println("Loaded ${screens.size} screens; model=$modelName; rules=$RULES_VERSION; dedupe=$useDedupe")

        File(runDir, "transcripts.jsonl").bufferedWriter().use { tf ->
            screens.forEachIndexed { idx, s ->
                val call = planCall(toTree(rawNodesFromJsonArray(s.nodes)), s.appPackage, hints[s.appPackage], p)
                val items = mutableListOf<JsonObject>()
                val errors = mutableListOf<JsonObject>()

                if (call != null) {
                    promptHashes += call.templateHash
                    val exact = if (useDedupe) dedupeCache[call.dedupeKey] else null
                    if (exact != null) {
                        totalDeduped++
                        items += exact
                    } else {
                        val res = eng.generate(call.prompt, STRICT_RESPONSE_SCHEMA_JSON)
                        totalCalls++
                        if (res.cached) totalCached++
                        totalLatency += res.latencySeconds
                        totalPromptTokens += res.promptTokens ?: 0
                        totalCompletionTokens += res.completionTokens ?: 0

                        val rawItems = res.parsed?.get("items") as? JsonArray
                        val errMsg = res.error ?: if (res.parsed != null && rawItems == null) "no items array in response" else null
                        if (errMsg != null) {
                            totalErrors++
                            errors += buildJsonObject {
                                put("segment", 0)
                                put("error", errMsg)
                            }
                        } else if (rawItems != null) {
                            val cleaned = rawItems.mapNotNull { it as? JsonObject }.map {
                                cleanupItem(normalizeItem(JsonObject(it + ("_segment" to JsonPrimitive(0)))))
                            }
                            if (useDedupe) dedupeCache[call.dedupeKey] = cleaned
                            items += cleaned
                        }

                        val lineObj = buildJsonObject {
                            put("snapshot_id", s.snapshotId)
                            put("app_package", s.appPackage)
                            put("segment", 0)
                            put("request", res.request)
                            put("response", res.response ?: JsonPrimitive(res.rawText))
                            put("parsed", res.parsed ?: JsonNull)
                            if (errMsg != null) put("error", errMsg) else put("error", JsonNull)
                            put("latency_s", res.latencySeconds)
                            put("cached", res.cached)
                            put("usage", buildJsonObject {
                                put("prompt_tokens", res.promptTokens ?: 0)
                                put("completion_tokens", res.completionTokens ?: 0)
                            })
                        }
                        tf.write(compactJson.encodeToString(lineObj))
                        tf.newLine()
                    }
                }

                predictions[s.snapshotId] = buildJsonObject {
                    put("app_package", s.appPackage)
                    put("items", JsonArray(items))
                    put("n_calls", if (call != null) 1 else 0)
                    put("errors", JsonArray(errors))
                }
                val n = idx + 1
                if (n % 25 == 0 || n == screens.size) {
                    val errNote = if (errors.isNotEmpty()) ", ${errors.size} errors" else ""
                    println("  [$n/${screens.size}] ${s.snapshotId}: ${items.size} items$errNote")
                }
            }
        }

        File(runDir, "predictions.json").writeText(prettyJson.encodeToString(JsonObject(predictions)))
        val configObj = buildJsonObject {
            put("model_name", modelName)
            put("model", eng.describeConfig)
            put("rules_version", RULES_VERSION)
            put("dedupe", useDedupe)
            put("prompt_template_hashes", buildJsonArray { promptHashes.sorted().forEach { add(JsonPrimitive(it)) } })
            put("hints_apps", buildJsonArray { hints.filterValues { !it.isNullOrEmpty() }.keys.sorted().forEach { add(JsonPrimitive(it)) } })
            put("snapshot_ids", buildJsonArray { screens.forEach { add(JsonPrimitive(it.snapshotId)) } })
            put("finished_at", Instant.now().toString())
            put("stats", buildJsonObject {
                put("calls", totalCalls)
                put("cached", totalCached)
                put("deduped", totalDeduped)
                put("errors", totalErrors)
                put("latency_s", totalLatency)
                put("prompt_tokens", totalPromptTokens)
                put("completion_tokens", totalCompletionTokens)
            })
        }
        File(runDir, "config.json").writeText(prettyJson.encodeToString(configObj))
        println(
            "  -> $modelName/$runDirName: calls=$totalCalls (cached=$totalCached, deduped=$totalDeduped, errors=$totalErrors), " +
                    "ptok=$totalPromptTokens, ctok=$totalCompletionTokens, lat=${"%.1f".format(totalLatency)}s"
        )
    }
}
