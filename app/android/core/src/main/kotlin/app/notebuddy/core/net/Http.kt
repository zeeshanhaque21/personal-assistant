package app.notebuddy.core.net

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** One shared OkHttp client for model downloads and the device LAN API. */
object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /** A client with no read timeout, used for long streaming downloads and uploads. */
    val streaming: OkHttpClient = client.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    /**
     * Remote LLM enrichment: a reply streams token by token, so the read timeout bounds the gap between chunks
     * and the call timeout bounds the whole request. A stalled provider fails the note's enrichment instead of
     * hanging it; [streaming] stays unbounded for model downloads.
     */
    val remoteLlm: OkHttpClient = client.newBuilder()
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(300, TimeUnit.SECONDS)
        .build()
}
