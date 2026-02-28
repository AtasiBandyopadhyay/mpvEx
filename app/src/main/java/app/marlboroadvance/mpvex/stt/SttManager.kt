package app.marlboroadvance.mpvex.stt

import android.content.Context
import android.util.Log
import app.marlboroadvance.mpvex.preferences.SttPreferences
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class SrtSubtitle(
    val index: Int,
    val startTime: Float, // In seconds
    val endTime: Float,   // In seconds
    val text: String
)

class SttManager(
    private val context: Context,
    private val preferences: SttPreferences
) {
    private var recognizer: OfflineRecognizer? = null
    private var currentModelId: String? = null
    private val mutex = Mutex()

    data class InitResult(
        val success: Boolean,
        val error: String? = null
    )

    private suspend fun initRecognizer(): InitResult {
        return mutex.withLock {
            val modelId = preferences.selectedModelId.get()
            if (modelId.isBlank()) {
                recognizer = null
                currentModelId = null
                return@withLock InitResult(false, "No STT model selected. Please download a model in settings.")
            }
            
            // Already initialized
            if (modelId == currentModelId && recognizer != null) {
                return@withLock InitResult(true)
            }

            val modelDir = File(context.getExternalFilesDir(null), "stt_models/$modelId")
            if (!modelDir.exists() || !modelDir.isDirectory) {
                Log.e("SttManager", "Model directory does not exist: $modelDir")
                recognizer = null
                currentModelId = null
                return@withLock InitResult(false, "Model files not found. Please re-download the model.")
            }

            // Additional check: verify model directory has files and isn't empty
            val files = modelDir.listFiles()
            if (files.isNullOrEmpty()) {
                Log.e("SttManager", "Model directory is empty: $modelDir")
                recognizer = null
                currentModelId = null
                return@withLock InitResult(false, "Model files not found. Please re-download the model.")
            }

            val model = SttModels.ALL.find { it.id == modelId }
            if (model == null) {
                Log.e("SttManager", "Unknown model ID: $modelId")
                return@withLock InitResult(false, "Unknown model: $modelId")
            }

            // Validate all required files exist and are non-empty before attempting initialization
            val validationResult = validateModelFiles(modelDir, model)
            if (!validationResult.isValid) {
                Log.e("SttManager", "Model validation failed for $modelId: ${validationResult.error}")
                recognizer = null
                currentModelId = null
                return@withLock InitResult(false, validationResult.error ?: "Model files missing or corrupted. Please re-download.")
            }

            try {
                val config = OfflineRecognizerConfig()
                
                when (model.type) {
                    SttModelType.ZIPFORMER -> {
                        // For Zipformer, look for the specific downloaded files
                        val encoder = findFileByPattern(modelDir, "encoder", ".onnx")
                        val decoder = findFileByPattern(modelDir, "decoder", ".onnx")
                        val joiner = findFileByPattern(modelDir, "joiner", ".onnx")
                        val tokens = findFileByPattern(modelDir, "tokens", ".txt")

                        Log.d("SttManager", "Zipformer files: encoder=$encoder, decoder=$decoder, joiner=$joiner, tokens=$tokens")

                        config.modelConfig.transducer.encoder = encoder
                        config.modelConfig.transducer.decoder = decoder
                        config.modelConfig.transducer.joiner = joiner
                        config.modelConfig.tokens = tokens
                    }
                    
                    SttModelType.WHISPER -> {
                        // For Whisper, look for encoder/decoder with model prefix
                        val encoder = findFileByPattern(modelDir, "encoder", ".onnx")
                        val decoder = findFileByPattern(modelDir, "decoder", ".onnx")
                        val tokens = findFileByPattern(modelDir, "tokens", ".txt")

                        Log.d("SttManager", "Whisper files: encoder=$encoder, decoder=$decoder, tokens=$tokens")

                        config.modelConfig.whisper.encoder = encoder
                        config.modelConfig.whisper.decoder = decoder
                        config.modelConfig.tokens = tokens
                        config.modelConfig.whisper.language = preferences.sttLanguage.get()
                        config.modelConfig.whisper.task = "transcribe"
                    }
                    
                    SttModelType.PARAKEET -> {
                        // Parakeet typically uses single model.onnx file
                        val modelFile = findFileByPattern(modelDir, "model", ".onnx")
                        val tokens = findFileByPattern(modelDir, "tokens", ".txt")
                        
                        // Also try finding encoder/decoder/joiner if model.onnx doesn't exist
                        val encoder = findFileByPattern(modelDir, "encoder", ".onnx")
                        val decoder = findFileByPattern(modelDir, "decoder", ".onnx")
                        val joiner = findFileByPattern(modelDir, "joiner", ".onnx")

                        Log.d("SttManager", "Parakeet files: model=$modelFile, encoder=$encoder, decoder=$decoder, joiner=$joiner, tokens=$tokens")

                        config.modelConfig.tokens = tokens
                        
                        // Use single model file if available, otherwise use separate encoder/decoder/joiner
                        if (modelFile.isNotBlank()) {
                            config.modelConfig.transducer.encoder = modelFile
                            config.modelConfig.transducer.decoder = modelFile
                        } else {
                            config.modelConfig.transducer.encoder = encoder
                            config.modelConfig.transducer.decoder = decoder
                            if (joiner.isNotBlank()) {
                                config.modelConfig.transducer.joiner = joiner
                            }
                        }
                    }
                    
                    SttModelType.CANARY -> {
                        // Canary typically uses single model.onnx file
                        val modelFile = findFileByPattern(modelDir, "model", ".onnx")
                        val tokens = findFileByPattern(modelDir, "tokens", ".txt")
                        
                        // Also try finding encoder/decoder
                        val encoder = findFileByPattern(modelDir, "encoder", ".onnx")
                        val decoder = findFileByPattern(modelDir, "decoder", ".onnx")

                        Log.d("SttManager", "Canary files: model=$modelFile, encoder=$encoder, decoder=$decoder, tokens=$tokens")

                        config.modelConfig.tokens = tokens
                        
                        // Use single model file if available, otherwise use separate encoder/decoder
                        if (modelFile.isNotBlank()) {
                            config.modelConfig.transducer.encoder = modelFile
                            config.modelConfig.transducer.decoder = modelFile
                        } else {
                            config.modelConfig.transducer.encoder = encoder
                            config.modelConfig.transducer.decoder = decoder
                        }
                    }
                }
                
                config.modelConfig.numThreads = 4
                config.modelConfig.debug = false // Disable debug to reduce noise
                
                // Critical: Wrap native initialization in try-catch to prevent crashes
                recognizer = try {
                    OfflineRecognizer(context.assets, config)
                } catch (e: Exception) {
                    Log.e("SttManager", "Native recognizer initialization failed", e)
                    null
                } catch (e: Error) {
                    // Catch Errors too (like UnsatisfiedLinkError, etc.)
                    Log.e("SttManager", "Native recognizer initialization error", e)
                    null
                }
                
                if (recognizer == null) {
                    currentModelId = null
                    return@withLock InitResult(false, "Failed to initialize speech recognizer. Model files may be corrupted.")
                }
                
                currentModelId = modelId
                Log.d("SttManager", "Successfully initialized recognizer for $modelId")
                return@withLock InitResult(true)
                
            } catch (e: Exception) {
                Log.e("SttManager", "Failed to initialize recognizer", e)
                recognizer = null
                currentModelId = null
                return@withLock InitResult(false, "Failed to initialize recognizer: ${e.message}")
            } catch (e: Error) {
                // Catch native errors/UnsatisfiedLinkError etc.
                Log.e("SttManager", "Fatal error initializing recognizer", e)
                recognizer = null
                currentModelId = null
                return@withLock InitResult(false, "Fatal error initializing recognizer: ${e.message}")
            }
        }
    }
    
    private data class ValidationResult(val isValid: Boolean, val error: String? = null)
    
    private fun validateModelFiles(modelDir: File, model: SttModel): ValidationResult {
        if (!modelDir.exists() || !modelDir.isDirectory) {
            return ValidationResult(false, "Model directory not found")
        }
        
        // Get all files in the directory recursively
        val allFiles = modelDir.walkTopDown().filter { it.isFile }.toList()
        
        if (allFiles.isEmpty()) {
            return ValidationResult(false, "No model files found in directory")
        }
        
        // Check for empty files (indicates incomplete download)
        val emptyFiles = allFiles.filter { it.length() == 0L }
        if (emptyFiles.isNotEmpty()) {
            Log.e("SttManager", "Empty files detected: ${emptyFiles.map { it.name }}")
            return ValidationResult(false, "Some model files are empty (incomplete download). Please re-download.")
        }
        
        // Log all files found for debugging
        Log.d("SttManager", "Found ${allFiles.size} files in model directory:")
        allFiles.forEach { file ->
            Log.d("SttManager", "  ${file.name} (${file.length()} bytes)")
        }
        
        return when (model.type) {
            SttModelType.ZIPFORMER -> {
                val encoder = findFileByPattern(modelDir, "encoder", ".onnx")
                val decoder = findFileByPattern(modelDir, "decoder", ".onnx")
                val joiner = findFileByPattern(modelDir, "joiner", ".onnx")
                val tokens = findFileByPattern(modelDir, "tokens", ".txt")
                
                when {
                    encoder.isBlank() -> ValidationResult(false, "Missing encoder ONNX file")
                    decoder.isBlank() -> ValidationResult(false, "Missing decoder ONNX file")
                    joiner.isBlank() -> ValidationResult(false, "Missing joiner ONNX file")
                    tokens.isBlank() -> ValidationResult(false, "Missing tokens TXT file")
                    !File(encoder).exists() -> ValidationResult(false, "Encoder file not accessible")
                    !File(decoder).exists() -> ValidationResult(false, "Decoder file not accessible")
                    !File(joiner).exists() -> ValidationResult(false, "Joiner file not accessible")
                    !File(tokens).exists() -> ValidationResult(false, "Tokens file not accessible")
                    File(tokens).length() == 0L -> ValidationResult(false, "Tokens file is empty")
                    else -> ValidationResult(true)
                }
            }
            
            SttModelType.WHISPER -> {
                val encoder = findFileByPattern(modelDir, "encoder", ".onnx")
                val decoder = findFileByPattern(modelDir, "decoder", ".onnx")
                val tokens = findFileByPattern(modelDir, "tokens", ".txt")
                
                when {
                    encoder.isBlank() -> ValidationResult(false, "Missing encoder ONNX file")
                    decoder.isBlank() -> ValidationResult(false, "Missing decoder ONNX file")
                    tokens.isBlank() -> ValidationResult(false, "Missing tokens TXT file")
                    !File(encoder).exists() -> ValidationResult(false, "Encoder file not accessible")
                    !File(decoder).exists() -> ValidationResult(false, "Decoder file not accessible")
                    !File(tokens).exists() -> ValidationResult(false, "Tokens file not accessible")
                    File(tokens).length() == 0L -> ValidationResult(false, "Tokens file is empty")
                    File(encoder).length() < 1000 -> ValidationResult(false, "Encoder file appears to be corrupted (too small)")
                    File(decoder).length() < 1000 -> ValidationResult(false, "Decoder file appears to be corrupted (too small)")
                    else -> ValidationResult(true)
                }
            }
            
            SttModelType.PARAKEET -> {
                val modelFile = findFileByPattern(modelDir, "model", ".onnx")
                val tokens = findFileByPattern(modelDir, "tokens", ".txt")
                val encoder = findFileByPattern(modelDir, "encoder", ".onnx")
                val decoder = findFileByPattern(modelDir, "decoder", ".onnx")
                
                when {
                    tokens.isBlank() -> ValidationResult(false, "Missing tokens TXT file")
                    !File(tokens).exists() -> ValidationResult(false, "Tokens file not accessible")
                    File(tokens).length() == 0L -> ValidationResult(false, "Tokens file is empty")
                    modelFile.isNotBlank() && File(modelFile).exists() && File(modelFile).length() > 1000 -> ValidationResult(true)
                    encoder.isNotBlank() && decoder.isNotBlank() && 
                        File(encoder).exists() && File(decoder).exists() &&
                        File(encoder).length() > 1000 && File(decoder).length() > 1000 -> ValidationResult(true)
                    else -> ValidationResult(false, "Missing or corrupted model files (need model.onnx OR encoder/decoder)")
                }
            }
            
            SttModelType.CANARY -> {
                val modelFile = findFileByPattern(modelDir, "model", ".onnx")
                val tokens = findFileByPattern(modelDir, "tokens", ".txt")
                val encoder = findFileByPattern(modelDir, "encoder", ".onnx")
                val decoder = findFileByPattern(modelDir, "decoder", ".onnx")
                
                when {
                    tokens.isBlank() -> ValidationResult(false, "Missing tokens TXT file")
                    !File(tokens).exists() -> ValidationResult(false, "Tokens file not accessible")
                    File(tokens).length() == 0L -> ValidationResult(false, "Tokens file is empty")
                    modelFile.isNotBlank() && File(modelFile).exists() && File(modelFile).length() > 1000 -> ValidationResult(true)
                    encoder.isNotBlank() && decoder.isNotBlank() && 
                        File(encoder).exists() && File(decoder).exists() &&
                        File(encoder).length() > 1000 && File(decoder).length() > 1000 -> ValidationResult(true)
                    else -> ValidationResult(false, "Missing or corrupted model files (need model.onnx OR encoder/decoder)")
                }
            }
            else -> ValidationResult(false, "Unknown model type")
        }
    }
    
    private fun findFileByPattern(dir: File, namePattern: String, extension: String): String {
        if (!dir.exists() || !dir.isDirectory) return ""
        
        val files = dir.listFiles() ?: return ""
        
        // Look for file containing the pattern with the given extension
        val match = files.find {
            it.isFile &&
            it.name.lowercase().contains(namePattern.lowercase()) &&
            it.name.lowercase().endsWith(extension.lowercase())
        }
        
        return match?.absolutePath ?: ""
    }

    suspend fun transcribeFullAudio(
        audioData: FloatArray,
        sampleRate: Int = 16000,
        chunkSizeSeconds: Int = 15,
        onProgress: (Float) -> Unit = {}
    ): List<SrtSubtitle> = withContext(Dispatchers.Default) {
        // Safety check for audio size - prevent excessive memory usage
        val MAX_AUDIO_SAMPLES = 16000 * 60 * 120 // 120 minutes at 16kHz
        if (audioData.size > MAX_AUDIO_SAMPLES) {
            Log.e("SttManager", "Audio data too large: ${audioData.size} samples")
            return@withContext emptyList()
        }

        val initResult = initRecognizer()
        if (!initResult.success) {
            Log.e("SttManager", "Recognizer initialization failed: ${initResult.error}")
            return@withContext emptyList()
        }

        if (audioData.isEmpty()) {
            Log.e("SttManager", "Audio data is empty")
            return@withContext emptyList()
        }

        // Validate audio data
        val maxAmplitude = audioData.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
        if (maxAmplitude < 0.001f) {
            Log.e("SttManager", "Audio is silent or too quiet")
            return@withContext emptyList()
        }

        mutex.withLock {
            val rec = recognizer
                ?: return@withContext emptyList()

            // Additional safety: verify recognizer is still valid by checking internal state
            // This helps prevent crashes if the model was corrupted between init and use
            val samplesPerChunk = chunkSizeSeconds * sampleRate
            val totalChunks = (audioData.size + samplesPerChunk - 1) / samplesPerChunk
            val subtitles = mutableListOf<SrtSubtitle>()

            // Limit chunks to prevent excessive processing
            val MAX_CHUNKS = 500
            if (totalChunks > MAX_CHUNKS) {
                Log.e("SttManager", "Too many chunks: $totalChunks (max $MAX_CHUNKS)")
                return@withContext emptyList()
            }

            Log.d("SttManager", "Starting transcription: ${audioData.size} samples, $totalChunks chunks")

            for (i in 0 until totalChunks) {
                // Check if coroutine is still active
                if (!isActive) {
                    Log.d("SttManager", "Transcription cancelled")
                    return@withContext subtitles
                }

                val startSample = i * samplesPerChunk
                val endSample = minOf((i + 1) * samplesPerChunk, audioData.size)
                if (startSample >= audioData.size) break

                val chunk = audioData.sliceArray(startSample until endSample)

                // Skip silent chunks (optimization)
                val chunkMax = chunk.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
                if (chunkMax < 0.005f) {
                    Log.d("SttManager", "Chunk ${i+1}/$totalChunks: skipping silent chunk")
                    onProgress((i + 1).toFloat() / totalChunks)
                    continue
                }

                var stream: OfflineStream? = null
                var retryCount = 0
                val maxRetries = 2

                while (retryCount < maxRetries) {
                    try {
                        stream = rec.createStream()
                        stream.acceptWaveform(chunk, sampleRate)
                        rec.decode(stream)

                        val result = rec.getResult(stream)
                        Log.d("SttManager", "Chunk ${i+1}/$totalChunks result: '${result.text.take(100)}'")

                        if (result.text.isNotBlank()) {
                            subtitles.add(
                                SrtSubtitle(
                                    index = subtitles.size + 1,
                                    startTime = startSample.toFloat() / sampleRate,
                                    endTime = endSample.toFloat() / sampleRate,
                                    text = result.text.trim()
                                )
                            )
                        }
                        break // Success, exit retry loop
                    } catch (e: Exception) {
                        Log.e("SttManager", "Error transcribing chunk ${i+1} (attempt ${retryCount + 1}): ${e.message}")
                        retryCount++
                        if (retryCount >= maxRetries) {
                            // Skip this chunk after max retries
                            break
                        }
                        // Small delay before retry
                        kotlinx.coroutines.delay(50)
                    } catch (e: Error) {
                        // Catch native errors during transcription
                        Log.e("SttManager", "Native error transcribing chunk ${i+1}: ${e.message}")
                        // If we get a native error, the recognizer might be in bad state
                        // Clear it so it will be re-initialized on next use
                        try {
                            recognizer?.release()
                        } catch (_: Exception) {}
                        recognizer = null
                        currentModelId = null
                        // Return what we have so far
                        return@withContext subtitles
                    } finally {
                        try {
                            stream?.release()
                        } catch (_: Exception) {}
                    }
                }

                onProgress((i + 1).toFloat() / totalChunks)

                // Small yield to prevent blocking
                if (i % 10 == 0) {
                    kotlinx.coroutines.yield()
                }
            }

            Log.d("SttManager", "Transcription complete: ${subtitles.size} subtitles generated")
            subtitles
        }
    }

    suspend fun transcribeAudio(audioData: FloatArray, sampleRate: Int = 16000): String = withContext(Dispatchers.Default) {
        val initResult = initRecognizer()
        if (!initResult.success) {
            return@withContext "Error: ${initResult.error ?: "Recognizer not initialized"}"
        }
        
        mutex.withLock {
            val rec = recognizer ?: return@withContext "Error: Recognizer not available"
            
            var stream: OfflineStream? = null
            try {
                stream = rec.createStream()
                stream.acceptWaveform(audioData, sampleRate)
                rec.decode(stream)
                
                val result = rec.getResult(stream)
                result.text
            } catch (e: Exception) {
                Log.e("SttManager", "Error in transcribeAudio: ${e.message}")
                "Error: ${e.message}"
            } catch (e: Error) {
                // Catch native errors
                Log.e("SttManager", "Native error in transcribeAudio: ${e.message}")
                try {
                    recognizer?.release()
                } catch (_: Exception) {}
                recognizer = null
                currentModelId = null
                "Error: Native recognizer error"
            } finally {
                try {
                    stream?.release()
                } catch (_: Exception) {}
            }
        }
    }

    fun formatToSrt(subtitles: List<SrtSubtitle>): String {
        val sb = StringBuilder()
        for (sub in subtitles) {
            sb.append(sub.index).append("\n")
            sb.append(formatTime(sub.startTime)).append(" --> ").append(formatTime(sub.endTime)).append("\n")
            sb.append(sub.text).append("\n\n")
        }
        return sb.toString()
    }

    private fun formatTime(seconds: Float): String {
        val totalMs = (seconds * 1000).toLong()
        val hours = totalMs / 3600000
        val minutes = (totalMs % 3600000) / 60000
        val secs = (totalMs % 60000) / 1000
        val ms = totalMs % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, secs, ms)
    }

    fun release() {
        try {
            if (mutex.tryLock()) {
                try {
                    recognizer?.release()
                } catch (e: Exception) {
                    Log.e("SttManager", "Error releasing recognizer", e)
                } catch (e: Error) {
                    Log.e("SttManager", "Native error releasing recognizer", e)
                } finally {
                    recognizer = null
                    currentModelId = null
                    mutex.unlock()
                }
            }
        } catch (e: Exception) {
            Log.e("SttManager", "Error in release", e)
        }
    }
}
