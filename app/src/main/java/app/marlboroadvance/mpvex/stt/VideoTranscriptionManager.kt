package app.marlboroadvance.mpvex.stt

import android.content.Context
import android.net.Uri
import android.util.Log
import app.marlboroadvance.mpvex.preferences.SttPreferences
import app.marlboroadvance.mpvex.preferences.SubtitlesPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Manager for video transcription operations outside of the player context.
 * Handles background transcription with proper error handling and progress tracking.
 */
class VideoTranscriptionManager(
    private val context: Context,
    private val sttPreferences: SttPreferences,
    private val subtitlesPreferences: SubtitlesPreferences,
    private val audioExtractor: AudioExtractor,
    private val sttManager: SttManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _transcriptionState = MutableStateFlow<TranscriptionState>(TranscriptionState.Idle)
    val transcriptionState: StateFlow<TranscriptionState> = _transcriptionState.asStateFlow()

    private val _transcriptionProgress = MutableStateFlow(0f)
    val transcriptionProgress: StateFlow<Float> = _transcriptionProgress.asStateFlow()

    private val _transcriptionResults = Channel<TranscriptionResult>(Channel.BUFFERED)
    val transcriptionResults = _transcriptionResults.receiveAsFlow()

    private var currentJob: Job? = null

    sealed class TranscriptionState {
        data object Idle : TranscriptionState()
        data class Extracting(val videoName: String) : TranscriptionState()
        data class Transcribing(val videoName: String, val progress: Float) : TranscriptionState()
        data class Saving(val videoName: String) : TranscriptionState()
        data class Success(val videoName: String, val subtitlePath: String, val lineCount: Int) : TranscriptionState()
        data class Error(val videoName: String, val error: String) : TranscriptionState()
        data class Cancelled(val videoName: String) : TranscriptionState()
    }

    data class TranscriptionResult(
        val success: Boolean,
        val videoUri: Uri,
        val videoName: String,
        val subtitlePath: String? = null,
        val lineCount: Int = 0,
        val error: String? = null
    )

    /**
     * Start transcription for a single video file.
     * This runs in a background coroutine and reports progress via state flows.
     */
    fun transcribeVideo(
        videoUri: Uri,
        videoName: String,
        outputFileName: String? = null
    ) {
        // Cancel any existing job
        cancelTranscription()

        currentJob = scope.launch {
            try {
                _transcriptionState.value = TranscriptionState.Extracting(videoName)
                _transcriptionProgress.value = 0.05f

                // Step 1: Extract audio
                val extractionResult = withContext(Dispatchers.IO) {
                    audioExtractor.extractAudio(videoUri)
                }

                if (!extractionResult.isSuccess) {
                    throw Exception(extractionResult.error ?: "Failed to extract audio")
                }

                val audioData = extractionResult.audioData
                if (audioData.isEmpty()) {
                    throw Exception("No audio data extracted from video")
                }

                Log.d(TAG, "Audio extracted: ${audioData.size} samples, ${extractionResult.durationMs}ms")
                _transcriptionProgress.value = 0.15f

                // Step 2: Transcribe with progress updates
                _transcriptionState.value = TranscriptionState.Transcribing(videoName, 0.15f)

                val subs = sttManager.transcribeFullAudio(audioData) { progress ->
                    val mappedProgress = 0.15f + (progress * 0.75f)
                    _transcriptionProgress.value = mappedProgress
                    _transcriptionState.value = TranscriptionState.Transcribing(videoName, mappedProgress)
                }

                if (subs.isEmpty()) {
                    throw Exception("No speech detected in the audio. Try a different video or check audio quality.")
                }

                // Step 3: Format to SRT
                _transcriptionState.value = TranscriptionState.Saving(videoName)
                _transcriptionProgress.value = 0.92f

                val srtContent = sttManager.formatToSrt(subs)

                // Step 4: Save to subtitles folder
                val destFile = saveSubtitleFile(videoUri, videoName, outputFileName, srtContent)

                _transcriptionProgress.value = 1.0f
                _transcriptionState.value = TranscriptionState.Success(
                    videoName = videoName,
                    subtitlePath = destFile.absolutePath,
                    lineCount = subs.size
                )

                // Send result to channel
                _transcriptionResults.send(
                    TranscriptionResult(
                        success = true,
                        videoUri = videoUri,
                        videoName = videoName,
                        subtitlePath = destFile.absolutePath,
                        lineCount = subs.size
                    )
                )

            } catch (e: CancellationException) {
                Log.d(TAG, "Transcription cancelled for $videoName")
                _transcriptionState.value = TranscriptionState.Cancelled(videoName)
                _transcriptionResults.send(
                    TranscriptionResult(
                        success = false,
                        videoUri = videoUri,
                        videoName = videoName,
                        error = "Cancelled"
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Transcription failed for $videoName: ${e.message}", e)
                val errorMsg = e.message ?: "Unknown error occurred"
                _transcriptionState.value = TranscriptionState.Error(videoName, errorMsg)
                _transcriptionResults.send(
                    TranscriptionResult(
                        success = false,
                        videoUri = videoUri,
                        videoName = videoName,
                        error = errorMsg
                    )
                )
            }
        }
    }

    /**
     * Cancel the current transcription job.
     */
    fun cancelTranscription() {
        currentJob?.cancel()
        currentJob = null
    }

    /**
     * Reset the state to idle.
     */
    fun resetState() {
        cancelTranscription()
        _transcriptionState.value = TranscriptionState.Idle
        _transcriptionProgress.value = 0f
    }

    /**
     * Save the subtitle file to the appropriate location.
     */
    private suspend fun saveSubtitleFile(
        videoUri: Uri,
        videoName: String,
        outputFileName: String?,
        srtContent: String
    ): File = withContext(Dispatchers.IO) {
        val baseName = videoName.substringBeforeLast('.', videoName)
        val finalFileName = outputFileName ?: "$baseName.generated.srt"

        // Determine save location
        val saveFolder = subtitlesPreferences.subtitleSaveFolder.get()

        val destFile = when {
            saveFolder.isNotBlank() -> {
                // Use the configured subtitle folder
                File(saveFolder, finalFileName)
            }
            videoUri.scheme == "file" -> {
                // Save next to the video file
                val videoPath = videoUri.path
                if (videoPath != null) {
                    val videoFile = File(videoPath)
                    File(videoFile.parentFile, finalFileName)
                } else {
                    // Fallback to app storage
                    File(context.getExternalFilesDir(null), "subtitles/$finalFileName")
                }
            }
            else -> {
                // Fallback to app storage
                File(context.getExternalFilesDir(null), "subtitles/$finalFileName")
            }
        }

        // Ensure parent directory exists
        destFile.parentFile?.mkdirs()

        // Write the file
        destFile.writeText(srtContent)

        Log.d(TAG, "Subtitle saved to: ${destFile.absolutePath}")
        destFile
    }

    /**
     * Check if a transcription is currently in progress.
     */
    fun isTranscribing(): Boolean {
        return currentJob?.isActive == true
    }

    /**
     * Clean up resources.
     */
    fun release() {
        cancelTranscription()
        scope.cancel()
    }

    companion object {
        private const val TAG = "VideoTranscriptionManager"
    }
}
