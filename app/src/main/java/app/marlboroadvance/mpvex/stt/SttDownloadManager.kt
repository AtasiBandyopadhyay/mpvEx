package app.marlboroadvance.mpvex.stt

import android.content.Context
import android.util.Log
import app.marlboroadvance.mpvex.preferences.SttPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.*
import java.util.zip.ZipInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

class SttDownloadManager(
    private val context: Context,
    private val client: OkHttpClient,
    private val preferences: SttPreferences
) {
    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    private val _isDownloading = MutableStateFlow<Set<String>>(emptySet())
    val isDownloading: StateFlow<Set<String>> = _isDownloading.asStateFlow()

    private val _downloadErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val downloadErrors: StateFlow<Map<String, String>> = _downloadErrors.asStateFlow()

    suspend fun downloadModel(model: SttModel): Result<Unit> = withContext(Dispatchers.IO) {
        if (_isDownloading.value.contains(model.id)) {
            return@withContext Result.failure(Exception("Download already in progress"))
        }

        _isDownloading.value += model.id
        _downloadProgress.value += (model.id to 0f)
        _downloadErrors.value -= model.id

        val modelDir = File(context.getExternalFilesDir(null), "stt_models/${model.id}")
        val tempDir = File(context.getExternalFilesDir(null), "stt_models/.temp_${model.id}")
        
        try {
            // Clean up any previous incomplete download
            if (tempDir.exists()) {
                tempDir.deleteRecursively()
            }
            tempDir.mkdirs()

            Log.d("SttDownloadManager", "Downloading model ${model.id} from: ${model.downloadUrl}")
            val request = Request.Builder().url(model.downloadUrl).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw Exception("Download failed: ${response.code}")

                val body = response.body ?: throw Exception("Empty response body")
                val totalBytes = body.contentLength()
                
                // Validate content length if available
                if (totalBytes > 0 && totalBytes < 1000) {
                    throw Exception("Download appears to be corrupted (too small: $totalBytes bytes)")
                }

                val tempFile = File(tempDir, "model_archive")
                var bytesRead = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(8192)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            bytesRead += read
                            if (totalBytes > 0) {
                                val progress = bytesRead.toFloat() / totalBytes
                                _downloadProgress.value += (model.id to progress)
                            }
                        }
                    }
                }

                // Validate downloaded file
                if (!tempFile.exists() || tempFile.length() == 0L) {
                    throw Exception("Downloaded file is empty or missing")
                }
                
                if (totalBytes > 0 && tempFile.length() != totalBytes) {
                    throw Exception("Download incomplete: ${tempFile.length()} of $totalBytes bytes")
                }

                // Clear existing model directory before extraction
                if (modelDir.exists()) {
                    Log.d("SttDownloadManager", "Removing existing model directory for ${model.id}")
                    modelDir.deleteRecursively()
                }
                modelDir.mkdirs()

                // Extract the model
                Log.d("SttDownloadManager", "Extracting model ${model.id}...")
                try {
                    if (model.downloadUrl.endsWith(".tar.bz2")) {
                        extractTarBz2(tempFile, modelDir)
                    } else {
                        unzip(tempFile, modelDir)
                    }
                } catch (e: Exception) {
                    // Clean up on extraction failure
                    modelDir.deleteRecursively()
                    throw Exception("Failed to extract model: ${e.message}")
                }
                
                // Verify extraction - check for required files
                val extractedFiles = modelDir.walkTopDown().filter { it.isFile }.toList()
                if (extractedFiles.isEmpty()) {
                    modelDir.deleteRecursively()
                    throw Exception("Extraction produced no files")
                }
                
                Log.d("SttDownloadManager", "Extracted ${extractedFiles.size} files:")
                extractedFiles.forEach { file ->
                    Log.d("SttDownloadManager", "  ${file.name} (${file.length()} bytes)")
                }
                
                // Verify required files exist based on model type
                val validationResult = validateExtractedFiles(modelDir, model)
                if (!validationResult.isValid) {
                    modelDir.deleteRecursively()
                    throw Exception("Missing required files: ${validationResult.error}")
                }

                // Clean up temp directory
                tempDir.deleteRecursively()

                // Update preferences only after successful verification
                val currentDownloaded = preferences.downloadedModels.get().toMutableSet()
                currentDownloaded.add(model.id)
                preferences.downloadedModels.set(currentDownloaded)

                if (preferences.selectedModelId.get().isBlank()) {
                    preferences.selectedModelId.set(model.id)
                }
                
                Log.d("SttDownloadManager", "Model ${model.id} downloaded and extracted successfully")
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Log.e("SttDownloadManager", "Failed to download model ${model.id}", e)
            // Clean up on any failure
            try {
                tempDir.deleteRecursively()
                // Only delete model dir if it appears to be incomplete
                if (modelDir.exists() && modelDir.walkTopDown().filter { it.isFile }.toList().isEmpty()) {
                    modelDir.deleteRecursively()
                }
            } catch (_: Exception) {}
            
            val errorMsg = e.message ?: "Unknown error"
            _downloadErrors.value += (model.id to errorMsg)
            Result.failure(e)
        } finally {
            _isDownloading.value -= model.id
            _downloadProgress.value -= model.id
        }
    }
    
    private data class ValidationResult(val isValid: Boolean, val error: String? = null)
    
    private fun validateExtractedFiles(modelDir: File, model: SttModel): ValidationResult {
        val files = modelDir.walkTopDown().filter { it.isFile }.toList()
        
        // Check for empty files
        val emptyFiles = files.filter { it.length() == 0L }
        if (emptyFiles.isNotEmpty()) {
            return ValidationResult(false, "Empty files found: ${emptyFiles.map { it.name }}")
        }
        
        return when (model.type) {
            SttModelType.ZIPFORMER -> {
                val hasEncoder = files.any { it.name.contains("encoder", ignoreCase = true) && it.name.endsWith(".onnx") }
                val hasDecoder = files.any { it.name.contains("decoder", ignoreCase = true) && it.name.endsWith(".onnx") }
                val hasJoiner = files.any { it.name.contains("joiner", ignoreCase = true) && it.name.endsWith(".onnx") }
                val hasTokens = files.any { it.name.contains("tokens", ignoreCase = true) && it.name.endsWith(".txt") }
                
                when {
                    !hasEncoder -> ValidationResult(false, "Missing encoder.onnx")
                    !hasDecoder -> ValidationResult(false, "Missing decoder.onnx")
                    !hasJoiner -> ValidationResult(false, "Missing joiner.onnx")
                    !hasTokens -> ValidationResult(false, "Missing tokens.txt")
                    else -> ValidationResult(true)
                }
            }
            SttModelType.WHISPER -> {
                val hasEncoder = files.any { it.name.contains("encoder", ignoreCase = true) && it.name.endsWith(".onnx") }
                val hasDecoder = files.any { it.name.contains("decoder", ignoreCase = true) && it.name.endsWith(".onnx") }
                val hasTokens = files.any { it.name.contains("tokens", ignoreCase = true) && it.name.endsWith(".txt") }
                
                when {
                    !hasEncoder -> ValidationResult(false, "Missing encoder.onnx")
                    !hasDecoder -> ValidationResult(false, "Missing decoder.onnx")
                    !hasTokens -> ValidationResult(false, "Missing tokens.txt")
                    else -> ValidationResult(true)
                }
            }
            SttModelType.PARAKEET, SttModelType.CANARY -> {
                val hasModel = files.any { it.name.contains("model", ignoreCase = true) && it.name.endsWith(".onnx") }
                val hasEncoder = files.any { it.name.contains("encoder", ignoreCase = true) && it.name.endsWith(".onnx") }
                val hasDecoder = files.any { it.name.contains("decoder", ignoreCase = true) && it.name.endsWith(".onnx") }
                val hasTokens = files.any { it.name.contains("tokens", ignoreCase = true) && it.name.endsWith(".txt") }
                
                when {
                    !hasTokens -> ValidationResult(false, "Missing tokens.txt")
                    !hasModel && !(hasEncoder && hasDecoder) -> ValidationResult(false, "Missing model files (need model.onnx OR encoder+decoder)")
                    else -> ValidationResult(true)
                }
            }
            else -> ValidationResult(false, "Unknown model type")
        }
    }

    fun deleteModel(modelId: String) {
        val modelDir = File(context.getExternalFilesDir(null), "stt_models/$modelId")
        if (modelDir.exists()) {
            modelDir.deleteRecursively()
        }
        val currentDownloaded = preferences.downloadedModels.get().toMutableSet()
        currentDownloaded.remove(modelId)
        preferences.downloadedModels.set(currentDownloaded)
        
        if (preferences.selectedModelId.get() == modelId) {
            preferences.selectedModelId.set("")
        }
    }

    fun isModelDownloaded(modelId: String): Boolean {
        val modelDir = File(context.getExternalFilesDir(null), "stt_models/$modelId")
        return modelDir.exists() && modelDir.listFiles()?.any { it.extension == "onnx" } == true
    }

    private fun extractTarBz2(bz2File: File, targetDir: File) {
        bz2File.inputStream().use { fileIn ->
            BufferedInputStream(fileIn).use { buffIn ->
                BZip2CompressorInputStream(buffIn).use { bzIn ->
                    TarArchiveInputStream(bzIn).use { tarIn ->
                        var entry = tarIn.nextTarEntry
                        while (entry != null) {
                            val name = entry.name
                            // Remove top-level directory if present
                            val cleanName = if (name.contains("/")) name.substringAfter("/") else name
                            if (cleanName.isBlank()) {
                                entry = tarIn.nextTarEntry
                                continue
                            }

                            val destFile = File(targetDir, cleanName)
                            if (entry.isDirectory) {
                                destFile.mkdirs()
                            } else {
                                destFile.parentFile?.mkdirs()
                                FileOutputStream(destFile).use { output ->
                                    tarIn.copyTo(output)
                                }
                            }
                            entry = tarIn.nextTarEntry
                        }
                    }
                }
            }
        }
    }

    private fun unzip(zipFile: File, targetDir: File) {
        zipFile.inputStream().use { fileIn ->
            ZipInputStream(fileIn).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val destFile = File(targetDir, entry.name)
                    if (entry.isDirectory) {
                        destFile.mkdirs()
                    } else {
                        destFile.parentFile?.mkdirs()
                        FileOutputStream(destFile).use { output ->
                            zip.copyTo(output)
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
    }
}
