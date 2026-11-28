package de.mimuc.senseeverything.contentextraction.harness

import de.mimuc.senseeverything.contentextraction.ExtractionProfile
import de.mimuc.senseeverything.contentextraction.Params
import de.mimuc.senseeverything.contentextraction.PromptStyle
import de.mimuc.senseeverything.contentextraction.SegmentCandidate
import de.mimuc.senseeverything.contentextraction.normalizeItem
import de.mimuc.senseeverything.contentextraction.planCalls
import de.mimuc.senseeverything.contentextraction.planSessionContainment
import de.mimuc.senseeverything.contentextraction.postprocess
import de.mimuc.senseeverything.contentextraction.rawNodesFromJsonArray
import de.mimuc.senseeverything.contentextraction.renderHintJson
import de.mimuc.senseeverything.contentextraction.segmentNormalizedLines
import de.mimuc.senseeverything.contentextraction.toTree
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
import kotlin.system.exitProcess

private val prettyJson = Json { prettyPrint = true }
private val compactJson = Json

private data class ScreenInput(
    val snapshotId: String,
    val appPackage: String,
    val timestamp: Long,
    val nodes: JsonArray
)

private fun parseProfile(name: String): ExtractionProfile = when (name.trim().lowercase()) {
    "v1" -> ExtractionProfile(
        style = PromptStyle.V1,
        sparseOutput = false,
        includeChrome = true,
        compactHints = false,
        includeHintExample = true
    )
    "v2-sparse" -> ExtractionProfile(
        style = PromptStyle.V2_SPARSE,
        sparseOutput = true,
        includeChrome = true,
        compactHints = false,
        includeHintExample = true
    )
    "v2-compact" -> ExtractionProfile(
        style = PromptStyle.V2_COMPACT,
        sparseOutput = true,
        includeChrome = true,
        compactHints = true,
        includeHintExample = true
    )
    "v2-compact-noex" -> ExtractionProfile(
        style = PromptStyle.V2_COMPACT,
        sparseOutput = true,
        includeChrome = true,
        compactHints = true,
        includeHintExample = false
    )
    "v2-compact-nochrome" -> ExtractionProfile(
        style = PromptStyle.V2_COMPACT,
        sparseOutput = true,
        includeChrome = false,
        compactHints = true,
        includeHintExample = true
    )
    "v2-compact-noex-nochrome" -> ExtractionProfile(
        style = PromptStyle.V2_COMPACT,
        sparseOutput = true,
        includeChrome = false,
        compactHints = true,
        includeHintExample = false
    )
    "v2-compact-full" -> ExtractionProfile(
        style = PromptStyle.V2_COMPACT,
        sparseOutput = false,
        includeChrome = true,
        compactHints = true,
        includeHintExample = true
    )
    "v2-compact-noex-full" -> ExtractionProfile(
        style = PromptStyle.V2_COMPACT,
        sparseOutput = false,
        includeChrome = true,
        compactHints = true,
        includeHintExample = false
    )
    "v2-compact-nochrome-full" -> ExtractionProfile(
        style = PromptStyle.V2_COMPACT,
        sparseOutput = false,
        includeChrome = false,
        compactHints = true,
        includeHintExample = true
    )
    "v1-whole" -> ExtractionProfile(
        style = PromptStyle.V1,
        sparseOutput = false,
        includeChrome = true,
        compactHints = false,
        includeHintExample = true,
        wholeScreen = true
    )
    "v1-nometa" -> ExtractionProfile(
        style = PromptStyle.V1,
        sparseOutput = false,
        includeChrome = true,
        compactHints = false,
        includeHintExample = true,
        dropAdditionalMetadata = true
    )
    else -> error("Unknown profile '$name'.")
}

private val GRID_PROFILES = listOf(
    "v1",
    "v2-compact-full",
    "v2-compact-noex-full",
    "v2-compact-nochrome-full",
    "v1-whole",
    "v1-nometa"
)

private fun extractExampleInputFromTxt(txt: String): String? {
    val startMarker = "\nExample input:\n"
    val endMarker = "\nExample output:\n"
    val s = txt.indexOf(startMarker)
    if (s < 0) return null
    val e = txt.indexOf(endMarker, s + startMarker.length)
    if (e < 0) return null
    return txt.substring(s + startMarker.length, e)
}

private fun loadHintsForProfile(
    apps: Set<String>,
    hintsTxtDir: File?,
    hintsJsonDir: File?,
    profile: ExtractionProfile,
    p: Params
): Map<String, String?> {
    return apps.associateWith { app ->
        val txtFile = hintsTxtDir?.let { File(it, "$app.txt") }?.takeIf { it.isFile }
        val jsonFile = hintsJsonDir?.let { File(it, "$app.json") }?.takeIf { it.isFile }
        if (profile.style == PromptStyle.V1 && !profile.compactHints && profile.includeHintExample && txtFile != null) {
            // Byte-identical frozen v1 hint block when exported .txt is supplied
            txtFile.readText()
        } else if (jsonFile != null) {
            val externalEx = txtFile?.readText()?.let(::extractExampleInputFromTxt)
            renderHintJson(
                hintJsonText = jsonFile.readText(),
                p = p,
                compact = profile.compactHints,
                includeExample = profile.includeHintExample,
                sparseExampleOutput = profile.sparseOutput,
                externalExampleInput = externalEx
            )
        } else {
            txtFile?.readText()
        }
    }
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
        .let { list -> if (list.any { it.timestamp > 0L }) list.sortedWith(compareBy<ScreenInput> { it.timestamp }.thenBy { it.snapshotId }) else list }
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
        Kotlin content-extraction harness (shared :content-extraction-core + LiteRT-LM JVM / Ollama / OpenAI)

        Required:
          --screens-dir <dir>       Directory of exported <snapshot_id>.json screens
          --runs-dir <dir>          Output root (e.g. ba-auswertung/data/content-extraction-runs)

        Hints (at least one recommended):
          --hints-dir <dir>         Directory of pre-rendered <package>.txt hints (for exact v1 parity + external examples)
          --hints-json-dir <dir>    Directory of <package>.json hints (ba-auswertung/scripts/python/content_extraction/hints)

        Backend (choose one, or --dry-run):
          --dry-run                 Inspect prompt sizes and call counts without calling any LLM
          --backend litertlm        Local LiteRT-LM JVM (0.20.0)
            --model-file <path>     Path to .litertlm file
            --device auto|gpu|cpu   Default: auto
            --litert-cache-dir <d>  Optional LiteRT shader/cache dir
          --models-json <path> --model-name <name> [--repo-root <ba-auswertung-root>]
                                    Load Ollama/OpenAI config directly from ba-auswertung models.json
          --backend ollama|openai   Manual HTTP config: --base-url, --model, [--ca-file], [--api-key-env]

        Options:
          --profiles <list|grid>    Comma-separated profiles or 'grid' (default: v1)
                                    Profiles: v1, v2-sparse, v2-compact, v2-compact-noex, v2-compact-nochrome
          --run-model-name <name>   Subdirectory under --runs-dir (default: model name)
          --tag <tag>               Tag suffix for run dir (default: kt -> D__rows__<profile>__kt)
          --ids <id1,id2,...>       Optional subset of snapshot IDs
          --max-num-tokens <n>      Context size (default: 8192)
          --max-output-tokens <n>   Max output tokens (default: 2048)
          --dedupe                  Enable Tier 1 lossless exact segment dedupe during the run
          --tier2w                  Enable Tier 1 + Tier 2w 2-min session-window containment dedupe
          --session-gap-ms <ms>     Tier 2w session gap threshold (default: 120000)
          --max-session-snaps <n>   Tier 2w max snapshots per session window (default: 64, i.e. 16 rows × 4)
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
                val defaultName = "gemma-4-e2b-litert-${eng.activeBackend}"
                eng to defaultName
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
    val hintsTxtDir = opts["hints-dir"]?.let(::File)
    val hintsJsonDir = opts["hints-json-dir"]?.let(::File)
    val filterIds = opts["ids"]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
    val screens = loadScreens(screensDir, filterIds)
    val profileNames = when (val raw = opts["profiles"] ?: "v1") {
        "grid" -> GRID_PROFILES
        else -> raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }
    val profiles = profileNames.map(::parseProfile)
    val p = Params()
    val apps = screens.map { it.appPackage }.toSet()

    if (opts["dry-run"] == "true") {
        println("Dry run across ${screens.size} screens (${apps.sorted().joinToString()})")
        println("%-26s %6s %8s %9s %9s".format("profile", "calls", "avg_chr", "est_ptok", "schema_chr"))
        for (profile in profiles) {
            val hints = loadHintsForProfile(apps, hintsTxtDir, hintsJsonDir, profile, p)
            var totalCalls = 0
            var totalChars = 0L
            for (s in screens) {
                val plan = planCalls(toTree(rawNodesFromJsonArray(s.nodes)), s.appPackage, hints[s.appPackage], p, profile)
                totalCalls += plan.calls.size
                totalChars += plan.calls.sumOf { it.prompt.length.toLong() }
            }
            val avgChars = if (totalCalls > 0) totalChars / totalCalls else 0
            val estTok = (avgChars / 3.4).toLong()
            println("%-26s %6d %8d %9d %9d".format(profile.label, totalCalls, avgChars, estTok, profile.responseSchemaJson.length))
        }
        return
    }

    val runsDir = File(opts["runs-dir"] ?: error("--runs-dir is required"))
    val tag = opts["tag"] ?: "kt"
    val useTier2w = opts["tier2w"] == "true"
    val useDedupe = useTier2w || opts["dedupe"] == "true"
    val sessionGapMs = opts["session-gap-ms"]?.toLong() ?: 120_000L
    val maxSessionSnaps = opts["max-session-snaps"]?.toInt() ?: 64
    val (backend, modelName) = buildBackend(opts, runsDir)

    data class HarnessSeg(
        val id: Int,
        val screen: ScreenInput,
        val call: de.mimuc.senseeverything.contentextraction.PlannedCall,
        val normalizedLines: Set<String>,
        val clipCount: Int
    )

    data class HarnessSegResult(
        val items: List<JsonObject>,
        val error: String?,
        val succeeded: Boolean
    )

    backend.use { eng ->
        println("Loaded ${screens.size} screens; model=$modelName; profiles=${profiles.map { it.label }}; dedupe=$useDedupe; tier2w=$useTier2w")
        for (profile in profiles) {
            val hints = loadHintsForProfile(apps, hintsTxtDir, hintsJsonDir, profile, p)
            val runDirName = "D__rows__${profile.label}__$tag"
            val runDir = File(runsDir, "$modelName/$runDirName").apply { mkdirs() }
            val predictions = linkedMapOf<String, JsonElement>()
            val resolvedPredictions = linkedMapOf<String, JsonElement>()
            val promptHashes = linkedSetOf<String>()
            val dedupeCache = linkedMapOf<String, List<JsonObject>>()

            var totalCalls = 0
            var totalCached = 0
            var totalDeduped = 0
            var totalContained = 0
            var totalErrors = 0
            var totalLatency = 0.0
            var totalPromptTokens = 0
            var totalCompletionTokens = 0

            // Partition chronological screens into Android-equivalent session windows (<= maxSessionSnaps, gap <= sessionGapMs)
            val windows: List<List<ScreenInput>> = if (!useTier2w) {
                screens.map { listOf(it) }
            } else {
                val out = mutableListOf<MutableList<ScreenInput>>()
                for (s in screens) {
                    val cur = out.lastOrNull()
                    if (cur == null || cur.size >= maxSessionSnaps || (s.timestamp > 0L && cur.last().timestamp > 0L && s.timestamp - cur.last().timestamp > sessionGapMs)) {
                        out += mutableListOf(s)
                    } else {
                        cur += s
                    }
                }
                out
            }

            File(runDir, "transcripts.jsonl").bufferedWriter().use { tf ->
                var screenCounter = 0
                for (window in windows) {
                    var nextId = 0
                    val plannedScreens = window.map { s ->
                        val plan = planCalls(toTree(rawNodesFromJsonArray(s.nodes)), s.appPackage, hints[s.appPackage], p, profile)
                        val segs = plan.calls.map { call ->
                            val seg = plan.screen.segments[call.segmentIndex]
                            HarnessSeg(
                                id = nextId++,
                                screen = s,
                                call = call,
                                normalizedLines = segmentNormalizedLines(seg, p),
                                clipCount = (if (seg.clippedTop) 1 else 0) + (if (seg.clippedBottom) 1 else 0)
                            )
                        }
                        Triple(s, plan, segs)
                    }
                    val allSegs = plannedScreens.flatMap { it.third }
                    val segById = allSegs.associateBy { it.id }
                    val containedBy = if (useTier2w) {
                        planSessionContainment(
                            allSegs.map { seg ->
                                SegmentCandidate(
                                    id = seg.id,
                                    appPackage = seg.screen.appPackage,
                                    templateHash = seg.call.templateHash,
                                    dedupeKey = seg.call.dedupeKey,
                                    timestamp = seg.screen.timestamp,
                                    clipCount = seg.clipCount,
                                    normalizedLines = seg.normalizedLines
                                )
                            }
                        )
                    } else {
                        emptyMap()
                    }
                    val resolvedById = HashMap<Int, HarnessSegResult>()
                    val forwardResolved = HashMap<Int, HarnessSegResult>()

                    fun runSeg(seg: HarnessSeg): HarnessSegResult {
                        val exact = if (useDedupe && seg.call.dedupeKey.isNotEmpty()) dedupeCache[seg.call.dedupeKey] else null
                        if (exact != null) {
                            totalDeduped++
                            return HarnessSegResult(exact, null, true)
                        }
                        val res = eng.generate(seg.call.prompt, profile.responseSchemaJson)
                        totalCalls++
                        if (res.cached) totalCached++
                        totalLatency += res.latencySeconds
                        totalPromptTokens += res.promptTokens ?: 0
                        totalCompletionTokens += res.completionTokens ?: 0

                        val rawItems = res.parsed?.get("items") as? JsonArray
                        val errMsg = res.error ?: if (res.parsed != null && rawItems == null) "no items array in response" else null
                        val parsedList = if (errMsg == null && rawItems != null) {
                            rawItems.mapNotNull { it as? JsonObject }.also {
                                if (useDedupe && seg.call.dedupeKey.isNotEmpty()) dedupeCache[seg.call.dedupeKey] = it
                            }
                        } else {
                            if (errMsg != null) totalErrors++
                            emptyList()
                        }

                        val lineObj = buildJsonObject {
                            put("snapshot_id", seg.screen.snapshotId)
                            put("app_package", seg.screen.appPackage)
                            put("segment", seg.call.segmentIndex)
                            put("request", res.request)
                            put("response", res.response ?: JsonPrimitive(res.rawText))
                            if (res.parsed != null) put("parsed", res.parsed) else put("parsed", kotlinx.serialization.json.JsonNull)
                            if (errMsg != null) put("error", errMsg) else put("error", kotlinx.serialization.json.JsonNull)
                            put("latency_s", res.latencySeconds)
                            put("cached", res.cached)
                            put("usage", buildJsonObject {
                                put("prompt_tokens", res.promptTokens ?: 0)
                                put("completion_tokens", res.completionTokens ?: 0)
                            })
                        }
                        tf.write(compactJson.encodeToString(lineObj))
                        tf.newLine()
                        return HarnessSegResult(parsedList, errMsg, errMsg == null)
                    }

                    for ((s, plan, segs) in plannedScreens) {
                        screenCounter++
                        val items = mutableListOf<JsonObject>()
                        val resolvedItems = mutableListOf<JsonObject>()
                        val errors = mutableListOf<JsonObject>()

                        for (seg in segs) {
                            promptHashes += seg.call.templateHash
                            val already = forwardResolved.remove(seg.id)
                            if (already != null) {
                                if (already.error != null) {
                                    errors += buildJsonObject {
                                        put("segment", seg.call.segmentIndex)
                                        put("error", already.error)
                                    }
                                } else {
                                    already.items.forEach { itObj ->
                                        val norm = normalizeItem(JsonObject(itObj + ("_segment" to JsonPrimitive(seg.call.segmentIndex))))
                                        items += norm
                                        resolvedItems += norm
                                    }
                                }
                                continue
                            }

                            val exact = if (useDedupe && seg.call.dedupeKey.isNotEmpty()) dedupeCache[seg.call.dedupeKey] else null
                            if (exact != null) {
                                totalDeduped++
                                resolvedById[seg.id] = HarnessSegResult(exact, null, true)
                                exact.forEach { itObj ->
                                    val norm = normalizeItem(JsonObject(itObj + ("_segment" to JsonPrimitive(seg.call.segmentIndex))))
                                    items += norm
                                    resolvedItems += norm
                                }
                                continue
                            }

                            val supId = containedBy[seg.id]
                            if (supId != null) {
                                val supSeg = segById.getValue(supId)
                                val supRes = resolvedById[supId] ?: runSeg(supSeg).also {
                                    resolvedById[supId] = it
                                    forwardResolved[supId] = it
                                }
                                if (supRes.succeeded && postprocess(supRes.items).isNotEmpty()) {
                                    totalContained++
                                    supRes.items.forEach { itObj ->
                                        resolvedItems += normalizeItem(JsonObject(itObj + ("_segment" to JsonPrimitive(seg.call.segmentIndex))))
                                    }
                                    val lineObj = buildJsonObject {
                                        put("snapshot_id", s.snapshotId)
                                        put("app_package", s.appPackage)
                                        put("segment", seg.call.segmentIndex)
                                        put("contained_in_snapshot_id", supSeg.screen.snapshotId)
                                        put("contained_in_segment", supSeg.call.segmentIndex)
                                        put("latency_s", 0.0)
                                        put("cached", false)
                                        put("usage", buildJsonObject {
                                            put("prompt_tokens", 0)
                                            put("completion_tokens", 0)
                                        })
                                    }
                                    tf.write(compactJson.encodeToString(lineObj))
                                    tf.newLine()
                                    continue
                                }
                            }

                            val res = runSeg(seg)
                            resolvedById[seg.id] = res
                            if (res.error != null) {
                                errors += buildJsonObject {
                                    put("segment", seg.call.segmentIndex)
                                    put("error", res.error)
                                }
                            } else {
                                res.items.forEach { itObj ->
                                    val norm = normalizeItem(JsonObject(itObj + ("_segment" to JsonPrimitive(seg.call.segmentIndex))))
                                    items += norm
                                    resolvedItems += norm
                                }
                            }
                        }

                        predictions[s.snapshotId] = buildJsonObject {
                            put("app_package", s.appPackage)
                            put("items", JsonArray(items))
                            put("n_calls", plan.calls.size)
                            put("errors", JsonArray(errors))
                        }
                        resolvedPredictions[s.snapshotId] = buildJsonObject {
                            put("app_package", s.appPackage)
                            put("items", JsonArray(resolvedItems))
                            put("n_calls", plan.calls.size)
                            put("errors", JsonArray(errors))
                        }
                        if (screenCounter % 25 == 0 || screenCounter == screens.size) {
                            val errNote = if (errors.isNotEmpty()) ", ${errors.size} errors" else ""
                            println("  [$screenCounter/${screens.size}] ${s.snapshotId}: ${plan.calls.size} segs, ${items.size} items$errNote")
                        }
                    }
                }
            }

            File(runDir, "predictions.json").writeText(prettyJson.encodeToString(JsonObject(predictions)))
            if (useTier2w) {
                File(runDir, "predictions_resolved.json").writeText(prettyJson.encodeToString(JsonObject(resolvedPredictions)))
            }
            val configObj = buildJsonObject {
                put("model_name", modelName)
                put("model", eng.describeConfig)
                put("condition", "D")
                put("geometry", "rows")
                put("rules_version", profile.label)
                put("profile", buildJsonObject {
                    put("style", profile.style.id)
                    put("sparse_output", profile.sparseOutput)
                    put("include_chrome", profile.includeChrome)
                    put("compact_hints", profile.compactHints)
                    put("include_hint_example", profile.includeHintExample)
                    put("dedupe", useDedupe)
                    put("tier2w", useTier2w)
                })
                put("prompt_template_hashes", buildJsonArray { promptHashes.sorted().forEach { add(JsonPrimitive(it)) } })
                put("hints_apps", buildJsonArray { hints.filterValues { !it.isNullOrEmpty() }.keys.sorted().forEach { add(JsonPrimitive(it)) } })
                put("snapshot_ids", buildJsonArray { screens.forEach { add(JsonPrimitive(it.snapshotId)) } })
                put("finished_at", Instant.now().toString())
                put("stats", buildJsonObject {
                    put("calls", totalCalls)
                    put("cached", totalCached)
                    put("deduped", totalDeduped)
                    put("contained", totalContained)
                    put("errors", totalErrors)
                    put("latency_s", totalLatency)
                    put("prompt_tokens", totalPromptTokens)
                    put("completion_tokens", totalCompletionTokens)
                })
            }
            File(runDir, "config.json").writeText(prettyJson.encodeToString(configObj))
            println(
                "  -> $modelName/$runDirName: calls=$totalCalls (cached=$totalCached, deduped=$totalDeduped, contained=$totalContained, errors=$totalErrors), " +
                        "ptok=$totalPromptTokens, ctok=$totalCompletionTokens, lat=${"%.1f".format(totalLatency)}s"
            )
        }
    }
}
