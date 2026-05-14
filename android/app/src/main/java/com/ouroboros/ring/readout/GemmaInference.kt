package com.ouroboros.ring.readout

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Lazy-loaded wrapper around Google AI Edge LiteRT-LM (`com.google.ai.edge.litertlm`).
 *
 * Loads `.litertlm` files from `<externalFilesDir>/models/`. The `.litertlm`
 * format is the runtime that AI Edge Gallery itself uses; we deliberately
 * picked it over MediaPipe's `.task` so users who already downloaded a
 * Gemma 4 model via Gallery can copy it across instead of re-downloading
 * a separately-packaged variant.
 *
 * The [Engine] is a process-wide singleton -- model load is expensive
 * (multi-GB mmap + GPU/CPU graph compile). Each [generate] / [generateStream]
 * creates a fresh [com.google.ai.edge.litertlm.Conversation] so repeated
 * calls don't share KV cache state across unrelated prompts.
 */
class GemmaInference private constructor(private val engine: Engine) {

    private fun conversationConfig() = ConversationConfig(
        samplerConfig = SamplerConfig(
            topK = 5,
            topP = 0.95,
            temperature = 0.1,
        ),
    )

    /**
     * Block until the model emits a complete answer. The conversation is
     * created and closed inside this call, so concurrent generations never
     * stomp each other's history.
     */
    suspend fun generate(prompt: String): String = withContext(Dispatchers.Default) {
        val sb = StringBuilder()
        engine.createConversation(conversationConfig()).use { conv ->
            conv.sendMessageAsync(prompt).collect { delta -> sb.append(delta) }
        }
        sb.toString()
    }

    /**
     * Stream the model's output as a Flow of cumulative strings. Each
     * emission contains everything generated so far -- consumers just
     * assign each emission directly into their state (the same contract
     * as the previous MediaPipe-backed version, so MainActivity didn't
     * need to change). The underlying LiteRT-LM flow gives deltas; this
     * wrapper accumulates them.
     *
     * The conversation lives for the duration of one prompt and is closed
     * when the flow terminates (normal or cancellation).
     */
    fun generateStream(prompt: String): Flow<String> = flow {
        engine.createConversation(conversationConfig()).use { conv ->
            val sb = StringBuilder()
            conv.sendMessageAsync(prompt).collect { delta ->
                sb.append(delta)
                emit(sb.toString())
            }
        }
    }.flowOn(Dispatchers.Default)

    fun close() { runCatching { engine.close() } }

    companion object {
        // The actual file names AI Edge Gallery writes to disk for the
        // Gemma 4 elastic models. E4B is the larger one (~3.66 GB);
        // E2B is the smaller variant (~1.5 GB).
        const val MODEL_E4B_NAME = "gemma-4-E4B-it.litertlm"
        const val MODEL_E2B_NAME = "gemma-4-E2B-it.litertlm"

        // Back-compat names retained for callers that still reference
        // them in UI strings; semantics are now "the bigger one" /
        // "the smaller one" rather than parameter counts.
        const val MODEL_4B_NAME = MODEL_E4B_NAME
        const val MODEL_1B_NAME = MODEL_E2B_NAME
        const val DEFAULT_MODEL_NAME = MODEL_E4B_NAME

        @Volatile private var instance: GemmaInference? = null
        @Volatile private var loadedName: String? = null

        fun modelFile(context: Context, name: String = DEFAULT_MODEL_NAME): File {
            val dir = File(context.getExternalFilesDir(null), "models")
            return File(dir, name)
        }

        /**
         * Discover the best on-disk model. E4B (effectively 4B params)
         * beats E2B; either is enough for the morning readout, but only
         * E4B is reliable for the JSON extraction path the voice journal
         * will need once it's wired in.
         */
        fun availableModelFile(context: Context): File? {
            val e4b = modelFile(context, MODEL_E4B_NAME)
            if (e4b.exists()) return e4b
            val e2b = modelFile(context, MODEL_E2B_NAME)
            if (e2b.exists()) return e2b
            return null
        }

        fun isAvailable(context: Context, name: String = DEFAULT_MODEL_NAME): Boolean =
            modelFile(context, name).exists()

        fun isAnyAvailable(context: Context): Boolean = availableModelFile(context) != null

        /** True iff the bigger model is on disk -- gates the journal LLM extractor. */
        fun isExtractionCapable(context: Context): Boolean =
            modelFile(context, MODEL_E4B_NAME).exists()

        fun isLoaded(): Boolean = instance != null

        fun loadedLabel(): String? = when (loadedName) {
            MODEL_E4B_NAME -> "Gemma 4 E4B"
            MODEL_E2B_NAME -> "Gemma 4 E2B"
            null -> null
            else -> loadedName
        }

        /**
         * Initialize and cache the engine. Picks the best on-disk model
         * unless [name] is passed explicitly. Throws if no model is on
         * disk -- callers should `isAnyAvailable` first.
         *
         * Backend default is CPU. The S24 Ultra (and any modern flagship)
         * runs Gemma 4 E4B on CPU at usable speed; switching to GPU is a
         * one-line change once we benchmark it. If you flip to GPU and
         * init starts failing, that's typically Adreno driver mismatch,
         * not the wrapper.
         */
        suspend fun get(context: Context, name: String? = null): GemmaInference =
            instance ?: withContext(Dispatchers.Default) {
                instance ?: run {
                    val file = if (name != null) modelFile(context, name)
                        else availableModelFile(context)
                            ?: error("No .litertlm on disk. Push one under ${File(context.getExternalFilesDir(null), "models").absolutePath}")
                    require(file.exists()) { "Model not at ${file.absolutePath}" }
                    val cfg = EngineConfig(
                        modelPath = file.absolutePath,
                        backend = Backend.CPU(),
                        maxNumTokens = 1024,
                        cacheDir = context.cacheDir.absolutePath,
                    )
                    val engine = Engine(cfg)
                    engine.initialize()
                    loadedName = file.name
                    GemmaInference(engine).also { instance = it }
                }
            }
    }
}
