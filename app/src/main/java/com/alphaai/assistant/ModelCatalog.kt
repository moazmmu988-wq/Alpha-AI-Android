package com.alphaai.assistant

/**
 * The 4 downloadable on-device chat models (the user picks one; it then
 * works with every character) plus the optional neural Arabic voice pack.
 *
 * All URLs and exact byte sizes were verified against the Hugging Face API
 * (non-gated public repos). Models 1-3 use bartowski's imatrix IQ4_XS
 * quantization (best quality-per-byte); model 0 stays classic Q4_K_M.
 */
object ModelCatalog {

    private const val HF = "https://huggingface.co"

    /**
     * [sha256] is the file's hash as published by Hugging Face (LFS oid).
     * It is checked after download, so a tampered mirror or a corrupted
     * transfer can never reach the engine.
     */
    data class Part(val path: String, val sizeBytes: Long, val sha256: String = "") {
        fun url(repo: String): String = "$HF/$repo/resolve/main/$path"
    }

    data class LocalModel(
        val id: String,
        val displayName: String,
        val ramLabel: String,
        val quant: String,
        val repo: String,
        val contextSize: Int,
        val parts: List<Part>
    ) {
        val totalBytes: Long get() = parts.sumOf { it.sizeBytes }
    }

    val MODELS: List<LocalModel> = listOf(
        LocalModel(
            "m0", "Qwen2.5 0.5B", "2 GB RAM", "Q4_K_M",
            "Qwen/Qwen2.5-0.5B-Instruct-GGUF", 2048,
            listOf(
                Part(
                    "qwen2.5-0.5b-instruct-q4_k_m.gguf", 491_400_032L,
                    "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"
                )
            )
        ),
        LocalModel(
            "m1", "Qwen2.5 1.5B", "3 GB RAM", "IQ4_XS (imatrix)",
            "bartowski/Qwen2.5-1.5B-Instruct-GGUF", 2048,
            listOf(
                Part(
                    "Qwen2.5-1.5B-Instruct-IQ4_XS.gguf", 895_731_968L,
                    "6a5911b95eacbfe2d5ac45b529c7de822530e4cb7a58ac162f16ae64e166dae4"
                )
            )
        ),
        LocalModel(
            "m2", "Qwen2.5 3B", "4-6 GB RAM", "IQ4_XS (imatrix)",
            "bartowski/Qwen2.5-3B-Instruct-GGUF", 4096,
            listOf(
                Part(
                    "Qwen2.5-3B-Instruct-IQ4_XS.gguf", 1_739_095_200L,
                    "8b41568ef1a91510c8c2aa0dcc0f1a8142c70e036cd311f9a0f3d1f24e284c04"
                )
            )
        ),
        LocalModel(
            "m3", "Qwen2.5 7B", "7-8+ GB RAM", "IQ4_XS (imatrix)",
            "bartowski/Qwen2.5-7B-Instruct-GGUF", 4096,
            listOf(
                Part(
                    "Qwen2.5-7B-Instruct-IQ4_XS.gguf", 4_218_473_152L,
                    "5695bf4927ce4a1548abb0f818da42c5ba5bf4b8578fed3d60a68d01ac48d698"
                )
            )
        )
    )

    /** The optional HD neural Arabic voice (Piper "kareem" via sherpa-onnx). */
    const val VOICE_ID = "voice_ar"
    const val VOICE_NAME = "HD Arabic voice (Kareem)"
    const val VOICE_REPO = "csukuangfj/vits-piper-ar_JO-kareem-medium"
    val VOICE_PARTS: List<Part> = listOf(
        Part(
            "ar_JO-kareem-medium.onnx", 63_201_421L,
            "f942091e1fdb7221b289256cc2238295b5472d326029532f79bb84836380fe53"
        ),
        Part("ar_JO-kareem-medium.onnx.json", 5_024L),
        Part("tokens.txt", 954L),
        Part("espeak-ng-data/ar_dict", 478_165L),
        Part("espeak-ng-data/intonations", 2_040L),
        Part("espeak-ng-data/phondata", 550_424L),
        Part("espeak-ng-data/phondata-manifest", 21_821L),
        Part("espeak-ng-data/phonindex", 39_074L),
        Part("espeak-ng-data/phontab", 55_796L)
    )
    val VOICE_TOTAL_BYTES: Long get() = VOICE_PARTS.sumOf { it.sizeBytes }

    fun modelById(id: String): LocalModel? = MODELS.firstOrNull { it.id == id }

    /** Best model for the device's reported total RAM. */
    fun recommendedFor(totalRamBytes: Long): LocalModel {
        val gb = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
        return when {
            gb < 2.2 -> MODELS[0]
            gb < 3.5 -> MODELS[1]
            gb < 6.5 -> MODELS[2]
            else -> MODELS[3]
        }
    }

    fun formatSize(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) String.format("%.1f GB", gb)
        else String.format("%.0f MB", bytes / (1024.0 * 1024.0))
    }
}
