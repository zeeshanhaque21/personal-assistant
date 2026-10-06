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
     * Bounded-deadline client for the remote LLM call. `streaming` deliberately has no read timeout (a model
     * download must not be cut off), but the enrichment request must not hang forever on a stalled provider:
     * a read timeout bounds the gap between SSE chunks and the call timeout bounds the whole exchange, so a
     * silent server surfaces as a failure the note can report instead of a note stuck processing. Derived from
     * [client] so connect/write timeouts and the connection pool are shared; [streaming] itself is unchanged.
     */
    val remoteLlm: OkHttpClient = client.newBuilder()
        .readTimeout(REMOTE_LLM_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(REMOTE_LLM_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** Longest gap allowed between SSE chunks before the enrichment call is abandoned. */
    const val REMOTE_LLM_READ_TIMEOUT_SECONDS: Long = 120

    /** Longest total wall time allowed for one enrichment completion. */
    const val REMOTE_LLM_CALL_TIMEOUT_SECONDS: Long = 300
}
