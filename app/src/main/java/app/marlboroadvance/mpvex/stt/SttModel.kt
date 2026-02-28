package app.marlboroadvance.mpvex.stt

import kotlinx.serialization.Serializable

@Serializable
data class SttModel(
    val id: String,
    val name: String,
    val description: String,
    val sizeMb: Int,
    val accuracy: Float, // 0.0 to 1.0
    val speed: Float,    // 0.0 to 1.0
    val languages: List<String>,
    val downloadUrl: String,
    val type: SttModelType = SttModelType.ZIPFORMER
)

enum class SttModelType {
    ZIPFORMER,
    WHISPER,
    PARAKEET,
    CANARY
}

object SttModels {
    val ALL = listOf(
        SttModel(
            id = "zipformer-en-2023-06-26",
            name = "Zipformer (EN)",
            description = "Ultra compact and fast offline Zipformer. Optimized for mobile.",
            sizeMb = 60,
            accuracy = 0.82f,
            speed = 0.98f,
            languages = listOf("en"),
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-zipformer-en-2023-06-26.tar.bz2",
            type = SttModelType.ZIPFORMER
        ),
        SttModel(
            id = "whisper-tiny-en",
            name = "Whisper Tiny (EN)",
            description = "OpenAI Whisper Tiny. Multilingual foundation, excellent quality.",
            sizeMb = 150,
            accuracy = 0.85f,
            speed = 0.85f,
            languages = listOf("en"),
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-tiny.en.tar.bz2",
            type = SttModelType.WHISPER
        ),
        SttModel(
            id = "parakeet-v3-tdt",
            name = "Parakeet V3 TDT",
            description = "NVIDIA Parakeet 0.6B V3. Ultra-fast TDT architecture with high accuracy.",
            sizeMb = 1100,
            accuracy = 0.92f,
            speed = 0.95f,
            languages = listOf("en"),
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2",
            type = SttModelType.PARAKEET
        ),
        SttModel(
            id = "canary-mini-flash",
            name = "Canary Mini Flash",
            description = "NVIDIA Canary 180M Flash. Extremely fast and multilingual.",
            sizeMb = 400,
            accuracy = 0.95f,
            speed = 0.98f,
            languages = listOf("en", "es", "fr", "de"),
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr.tar.bz2",
            type = SttModelType.CANARY
        )
    )
}
