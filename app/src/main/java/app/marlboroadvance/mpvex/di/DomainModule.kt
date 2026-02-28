package app.marlboroadvance.mpvex.di

import app.marlboroadvance.mpvex.domain.anime4k.Anime4KManager
import app.marlboroadvance.mpvex.stt.SttManager
import app.marlboroadvance.mpvex.stt.AudioExtractor
import app.marlboroadvance.mpvex.stt.VideoTranscriptionManager
import app.marlboroadvance.mpvex.repository.wyzie.WyzieSearchRepository
import app.marlboroadvance.mpvex.stt.SttDownloadManager
import okhttp3.OkHttpClient
import org.koin.dsl.module
import org.koin.android.ext.koin.androidContext
import java.util.concurrent.TimeUnit

val domainModule = module {
    single {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
    single { Anime4KManager(androidContext()) }
    single { WyzieSearchRepository(androidContext(), get(), get(), get()) }
    single { SttDownloadManager(androidContext(), get(), get()) }
    single { SttManager(androidContext(), get()) }
    single { AudioExtractor(androidContext()) }
    factory {
        VideoTranscriptionManager(
            context = androidContext(),
            sttPreferences = get(),
            subtitlesPreferences = get(),
            audioExtractor = get(),
            sttManager = get()
        )
    }
}
