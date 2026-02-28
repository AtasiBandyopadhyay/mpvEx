package app.marlboroadvance.mpvex.stt

import android.content.Context
import android.media.*
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioExtractor(private val context: Context) {

    data class AudioExtractionResult(
        val audioData: FloatArray,
        val sampleRate: Int,
        val durationMs: Long,
        val error: String? = null
    ) {
        val isSuccess: Boolean get() = error == null && audioData.isNotEmpty()
    }

    /**
     * Maximum audio duration to process (in minutes). Longer videos will be truncated.
     * This prevents memory issues and excessive processing time.
     */
    private val MAX_AUDIO_DURATION_MINUTES = 120

    /**
     * Maximum memory buffer size (in samples) - approximately 5 minutes at 16kHz
     */
    private val MAX_BUFFER_SIZE = 16000 * 60 * 5

    /**
     * Extract audio from video file.
     * For file:// URIs, copies to temp location first to avoid MPV file lock.
     * For content:// URIs, uses MediaExtractor directly.
     */
    suspend fun extractAudio(videoUri: Uri): AudioExtractionResult = withContext(Dispatchers.IO) {
        Log.d("AudioExtractor", "Starting audio extraction from: $videoUri")

        try {
            when (videoUri.scheme) {
                "file" -> extractFromFile(videoUri)
                "content" -> extractWithMediaExtractor(videoUri)
                else -> AudioExtractionResult(floatArrayOf(), 16000, 0, "Unsupported URI scheme: ${videoUri.scheme}")
            }
        } catch (e: OutOfMemoryError) {
            Log.e("AudioExtractor", "Out of memory during extraction", e)
            AudioExtractionResult(floatArrayOf(), 16000, 0, "Video is too large to process. Try a shorter video.")
        } catch (e: Exception) {
            Log.e("AudioExtractor", "Unexpected error during extraction", e)
            AudioExtractionResult(floatArrayOf(), 16000, 0, "Failed to extract audio: ${e.message}")
        }
    }

    /**
     * For file:// URIs - copy to temp location first to avoid MPV file lock
     */
    private suspend fun extractFromFile(videoUri: Uri): AudioExtractionResult {
        val originalPath = videoUri.path ?: return AudioExtractionResult(
            floatArrayOf(), 16000, 0, "Invalid file path"
        )

        val tempFile = File(context.cacheDir, "stt_temp_video_${System.currentTimeMillis()}.mp4")
        
        try {
            // Copy file to temp location
            Log.d("AudioExtractor", "Copying file to temp location: ${tempFile.absolutePath}")
            File(originalPath).inputStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    input.copyTo(output)
                }
            }
            
            // Now extract from the temp file
            return extractWithMediaExtractor(Uri.fromFile(tempFile))
            
        } catch (e: Exception) {
            Log.e("AudioExtractor", "Error copying file: ${e.message}", e)
            return AudioExtractionResult(floatArrayOf(), 16000, 0, "Failed to access video file: ${e.message}")
        } finally {
            // Clean up temp file
            tempFile.delete()
        }
    }

    /**
     * Extract audio using Android MediaExtractor with robust error handling
     */
    private fun extractWithMediaExtractor(videoUri: Uri): AudioExtractionResult {
        Log.d("AudioExtractor", "Using MediaExtractor for: $videoUri")

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
            extractor.setDataSource(context, videoUri, null)
        } catch (e: Exception) {
            Log.e("AudioExtractor", "Failed to set data source: ${e.message}")
            extractor.release()
            return AudioExtractionResult(floatArrayOf(), 16000, 0, "Cannot access video: ${e.message}")
        } catch (e: Error) {
            Log.e("AudioExtractor", "Native error setting data source: ${e.message}")
            extractor.release()
            return AudioExtractionResult(floatArrayOf(), 16000, 0, "Cannot access video file format")
        }

        // Log all tracks for debugging
        Log.d("AudioExtractor", "Found ${extractor.trackCount} track(s)")
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: "unknown"
            Log.d("AudioExtractor", "Track $i: $mime")
        }

        val audioTrackIndex = findAudioTrack(extractor)
        if (audioTrackIndex < 0) {
            extractor.release()
            return AudioExtractionResult(floatArrayOf(), 16000, 0, "No audio track found in video")
        }

        extractor.selectTrack(audioTrackIndex)
        val format = extractor.getTrackFormat(audioTrackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        // Get duration if available
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
            format.getLong(MediaFormat.KEY_DURATION)
        } else 0L

        // Check if video is too long
        val durationMinutes = durationUs / (1000L * 1000L * 60L)
        if (durationMinutes > MAX_AUDIO_DURATION_MINUTES) {
            extractor.release()
            return AudioExtractionResult(floatArrayOf(), 16000, 0,
                "Video is too long (${durationMinutes} minutes). Maximum supported is ${MAX_AUDIO_DURATION_MINUTES} minutes.")
        }

        Log.d("AudioExtractor", "Audio format: $mime, SampleRate: $sampleRate, Channels: $channelCount, Duration: ${durationMinutes}min")

        codec = try {
            MediaCodec.createDecoderByType(mime)
        } catch (e: Exception) {
            Log.e("AudioExtractor", "Failed to create decoder for $mime: ${e.message}")
            extractor.release()
            return AudioExtractionResult(floatArrayOf(), 16000, 0, "Failed to create audio decoder: ${e.message}")
        } catch (e: Error) {
            Log.e("AudioExtractor", "Native error creating decoder: ${e.message}")
            extractor.release()
            return AudioExtractionResult(floatArrayOf(), 16000, 0, "Unsupported audio codec")
        }

        try {
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            Log.e("AudioExtractor", "Failed to configure/start codec: ${e.message}")
            codec.release()
            extractor.release()
            return AudioExtractionResult(floatArrayOf(), 16000, 0, "Failed to initialize audio decoder")
        }

        val info = MediaCodec.BufferInfo()
        val allAudio = mutableListOf<FloatArray>()
        var isExtractorDone = false
        var isDecoderDone = false
        var decodeError: String? = null
        var totalSamplesProcessed = 0

        try {
            while (!isDecoderDone) {
                // Check memory usage periodically
                if (totalSamplesProcessed > MAX_BUFFER_SIZE) {
                    decodeError = "Audio is too large to process. Try a shorter video."
                    break
                }

                // Feed input buffers
                if (!isExtractorDone) {
                    val inputBufferIndex = try {
                        codec.dequeueInputBuffer(10000)
                    } catch (e: Exception) {
                        -1
                    }
                    if (inputBufferIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputBufferIndex)
                        if (inputBuffer != null) {
                            val sampleSize = try {
                                extractor.readSampleData(inputBuffer, 0)
                            } catch (e: Exception) {
                                -1
                            }
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inputBufferIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                isExtractorDone = true
                            } else {
                                codec.queueInputBuffer(inputBufferIndex, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                // Drain output buffers
                val outputBufferIndex = try {
                    codec.dequeueOutputBuffer(info, 10000)
                } catch (e: Exception) {
                    MediaCodec.INFO_TRY_AGAIN_LATER
                }

                when {
                    outputBufferIndex >= 0 -> {
                        val outputBuffer = codec.getOutputBuffer(outputBufferIndex)
                        if (outputBuffer != null && info.size > 0) {
                            val outputFormat = codec.getOutputFormat(outputBufferIndex)
                            val encoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            } else {
                                AudioFormat.ENCODING_PCM_16BIT
                            }

                            val floatData = try {
                                when (encoding) {
                                    AudioFormat.ENCODING_PCM_FLOAT -> {
                                        val pcmData = FloatArray(info.size / 4)
                                        outputBuffer.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(pcmData)
                                        processFloatPcm(pcmData, sampleRate, channelCount)
                                    }
                                    else -> {
                                        val pcmData = ShortArray(info.size / 2)
                                        outputBuffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcmData)
                                        processPcm(pcmData, sampleRate, channelCount)
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e("AudioExtractor", "Error processing audio buffer: ${e.message}")
                                FloatArray(0)
                            }

                            if (floatData.isNotEmpty()) {
                                allAudio.add(floatData)
                                totalSamplesProcessed += floatData.size
                            }
                        }

                        try {
                            codec.releaseOutputBuffer(outputBufferIndex, false)
                        } catch (e: Exception) {
                            Log.e("AudioExtractor", "Error releasing output buffer: ${e.message}")
                        }

                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            isDecoderDone = true
                        }
                    }
                    outputBufferIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (isExtractorDone) {
                            // Give decoder time to finish
                            Thread.sleep(10)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("AudioExtractor", "Error during decoding: ${e.message}", e)
            decodeError = "Decoding error: ${e.message}"
        } catch (e: Error) {
            Log.e("AudioExtractor", "Native error during decoding: ${e.message}")
            decodeError = "Native decoding error"
        } finally {
            try {
                codec.stop()
            } catch (e: Exception) {}
            try {
                codec.release()
            } catch (e: Exception) {}
            try {
                extractor.release()
            } catch (e: Exception) {}
        }

        if (decodeError != null) {
            return AudioExtractionResult(floatArrayOf(), 16000, 0, decodeError)
        }

        val totalSize = allAudio.sumOf { it.size }
        if (totalSize == 0) {
            return AudioExtractionResult(floatArrayOf(), 16000, 0, "No audio data extracted")
        }

        // Combine audio chunks efficiently
        val result = FloatArray(totalSize)
        var offset = 0
        for (chunk in allAudio) {
            System.arraycopy(chunk, 0, result, offset, chunk.size)
            offset += chunk.size
        }

        val maxAbs = result.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
        val durationMs = (result.size * 1000L) / 16000

        if (maxAbs < 0.001f) {
            return AudioExtractionResult(result, 16000, durationMs, "Audio appears to be silent")
        }

        return AudioExtractionResult(result, 16000, durationMs)
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) return i
        }
        return -1
    }

    private fun processFloatPcm(pcm: FloatArray, sampleRate: Int, channelCount: Int): FloatArray {
        val monoPcm = if (channelCount > 1) {
            val result = FloatArray(pcm.size / channelCount)
            for (i in result.indices) {
                var sum = 0f
                for (c in 0 until channelCount) {
                    sum += pcm[i * channelCount + c]
                }
                result[i] = sum / channelCount
            }
            result
        } else pcm

        return if (sampleRate != 16000) resample(monoPcm, sampleRate, 16000) else monoPcm
    }

    private fun processPcm(pcm: ShortArray, sampleRate: Int, channelCount: Int): FloatArray {
        val monoPcm = if (channelCount > 1) {
            val result = FloatArray(pcm.size / channelCount)
            for (i in result.indices) {
                var sum = 0f
                for (c in 0 until channelCount) {
                    sum += pcm[i * channelCount + c].toFloat()
                }
                result[i] = sum / (channelCount * 32768f)
            }
            result
        } else {
            FloatArray(pcm.size) { pcm[it] / 32768f }
        }

        return if (sampleRate != 16000) resample(monoPcm, sampleRate, 16000) else monoPcm
    }

    private fun resample(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (fromRate == toRate) return input
        val ratio = fromRate.toDouble() / toRate.toDouble()
        val outputSize = (input.size / ratio).toInt()
        val output = FloatArray(outputSize)
        for (i in 0 until outputSize) {
            val index = i * ratio
            val left = index.toInt()
            val right = minOf(left + 1, input.size - 1)
            val weight = (index - left).toFloat()
            output[i] = input[left] * (1 - weight) + input[right] * weight
        }
        return output
    }
}
