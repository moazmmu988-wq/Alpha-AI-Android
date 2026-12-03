package com.alphaai.assistant

/**
 * The on-device model catalog. Every URL and byte size below was verified
 * against the Hugging Face API (repos are public and non-gated).
 *
 * Base families: Qwen2.5-Instruct (great Arabic + English, science, math)
 * and Qwen2.5-Coder-Instruct (programming, for ALPHA).
 */
object ModelCatalog {

    private const val HF = "https://huggingface.co"

    data class ModelFile(val fileName: String, val sizeBytes: Long) {
        fun url(repo: String): String = "$HF/$repo/resolve/main/$fileName"
    }

    data class Tier(
        val id: String,
        val ramLabel: String,
        val paramsLabel: String,
        val repo: String,
        val contextSize: Int,
        val files: List<ModelFile>
    ) {
        val totalBytes: Long get() = files.sumOf { it.sizeBytes }
    }

    fun displayName(persona: Persona, tier: Tier): String =
        (if (persona == Persona.ALPHA) "Qwen2.5-Coder " else "Qwen2.5 ") + tier.paramsLabel

    fun tiersFor(persona: Persona): List<Tier> {
        val coder = persona == Persona.ALPHA
        val base = if (coder) "qwen2.5-coder" else "qwen2.5"
        val family = if (coder) "Qwen2.5-Coder" else "Qwen2.5"
        fun repo(params: String) = "Qwen/$family-$params-Instruct-GGUF"
        return listOf(
            Tier(
                "S", "2 GB RAM", "0.5B", repo("0.5B"), 2048,
                listOf(ModelFile("$base-0.5b-instruct-q4_k_m.gguf", 491_400_032L))
            ),
            Tier(
                "M", "3 GB RAM", "1.5B", repo("1.5B"), 2048,
                listOf(ModelFile("$base-1.5b-instruct-q4_k_m.gguf", 1_117_320_736L))
            ),
            Tier(
                "L", "5-6 GB RAM", "3B", repo("3B"), 4096,
                listOf(ModelFile("$base-3b-instruct-q4_k_m.gguf", 2_104_932_768L))
            ),
            Tier(
                "XL", "7-8 GB RAM", "7B", repo("7B"), 4096,
                if (coder) {
                    listOf(ModelFile("$base-7b-instruct-q4_k_m.gguf", 4_683_073_536L))
                } else {
                    listOf(
                        ModelFile("$base-7b-instruct-q4_k_m-00001-of-00002.gguf", 3_993_201_344L),
                        ModelFile("$base-7b-instruct-q4_k_m-00002-of-00002.gguf", 689_872_288L)
                    )
                }
            )
        )
    }

    /** Picks the best tier for the device's reported total RAM. */
    fun tierForRam(totalRamBytes: Long): Tier {
        val gb = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
        return when {
            gb < 2.2 -> tiersFor(Persona.KITTY)[0]
            gb < 3.5 -> tiersFor(Persona.KITTY)[1]
            gb < 6.5 -> tiersFor(Persona.KITTY)[2]
            else -> tiersFor(Persona.KITTY)[3]
        }
    }

    fun tierById(persona: Persona, id: String): Tier =
        tiersFor(persona).first { it.id == id }

    fun formatSize(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) String.format("%.1f GB", gb)
        else String.format("%.0f MB", bytes / (1024.0 * 1024.0))
    }
}
