package com.alphaai.assistant

import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import dev.ffmpegkit.llama.LlamaModel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Thin singleton around the llama.cpp Android engine
 * (dev.ffmpegkit-maintained:llama-android). One model stays loaded at a time;
 * switching characters swaps the model.
 */
object LlmEngine {

    private val mutex = Mutex()
    private var current: LlamaModel? = null
    private var currentPath: String? = null

    val loadedModelPath: String? get() = currentPath

    suspend fun ensureLoaded(path: String, config: LlamaConfig): LlamaModel = mutex.withLock {
        val existing = current
        if (existing != null && currentPath == path && existing.isLoaded) {
            return@withLock existing
        }
        if (existing != null) {
            runCatching { Llama.releaseModel(existing) }
            current = null
            currentPath = null
        }
        val model = Llama.loadModel(modelPath = path, config = config)
        current = model
        currentPath = path
        model
    }

    suspend fun complete(
        model: LlamaModel,
        prompt: String,
        systemPrompt: String,
        maxTokens: Int
    ): String {
        val result = Llama.complete(
            model = model,
            prompt = prompt,
            systemPrompt = systemPrompt,
            maxTokens = maxTokens
        )
        return result.text.trim()
    }

    /** Best-effort release; called on teardown paths where no inference runs. */
    fun release() {
        val model = current ?: return
        current = null
        currentPath = null
        runCatching { Llama.releaseModel(model) }
    }
}
