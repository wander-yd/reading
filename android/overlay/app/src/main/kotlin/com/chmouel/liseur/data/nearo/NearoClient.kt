package com.chmouel.liseur.data.nearo

import com.chmouel.liseur.data.remote.PrivateAddress
import com.chmouel.liseur.data.remote.RemoteHttp
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** Where reading progress goes, and the key that lets it in. */
class NearoTarget private constructor(val url: HttpUrl, val key: String) {

    companion object {
        const val DEFAULT_URL = "https://nearo-app.onrender.com/api/reading"

        /**
         * How every reading key starts. Anything else is refused, above all
         * Nearo's device token, which opens the whole account.
         */
        const val KEY_PREFIX = "nearo-read-"

        /**
         * Reads what was pasted: a reading key, or an address, a space and
         * a key for a server other than [DEFAULT_URL]. Null when it is
         * neither, or when the key would cross the internet unencrypted.
         */
        fun parse(pasted: String, defaultUrl: String = DEFAULT_URL): NearoTarget? {
            val parts = pasted.trim().split(Regex("\\s+"))
            val (address, key) = when (parts.size) {
                1 -> defaultUrl to parts[0]
                2 -> parts[0] to parts[1]
                else -> return null
            }
            if (!key.startsWith(KEY_PREFIX) || key == KEY_PREFIX || key.any { it !in '!'..'~' }) return null
            val url = address.toHttpUrlOrNull() ?: return null
            if (!url.isHttps && !PrivateAddress.matches(url)) return null
            return NearoTarget(url, key)
        }
    }
}

/** Everything about one book that leaves the phone. */
data class NearoBook(
    /** SHA-256 of the book's file, so moving or importing it again keeps its row. */
    val id: String,
    val title: String,
    val author: String?,
    val percent: Int,
    val lastRead: Long,
    val finished: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("author", author ?: JSONObject.NULL)
        .put("percent", percent)
        .put("lastRead", Instant.ofEpochMilli(lastRead).toString())
        .put("finished", finished)
}

enum class NearoAnswer {
    ACCEPTED,

    /** The key is wrong or was cancelled; only a new one helps. */
    KEY_REFUSED,

    /** The server will not take this book as it is. */
    BOOK_REFUSED,

    /** No network, or a server that is not itself right now. */
    TRY_LATER,
}

/** Puts books on Nearo's reading list. */
class NearoClient(
    client: OkHttpClient = RemoteHttp.default(),
) {
    private val client = client.newBuilder()
        // The key goes to the address it was made for and nowhere else.
        .followRedirects(false)
        .followSslRedirects(false)
        // Nearo's server sleeps when idle and takes about a minute to wake.
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    suspend fun send(target: NearoTarget, books: List<NearoBook>): NearoAnswer = withContext(Dispatchers.IO) {
        val body = JSONObject().put("books", JSONArray(books.map(NearoBook::toJson))).toString()
        val request = Request.Builder()
            .url(target.url)
            .header("Authorization", "Bearer ${target.key}")
            .put(body.toByteArray().toRequestBody(JSON))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    in 200..299 -> NearoAnswer.ACCEPTED
                    401, 403 -> NearoAnswer.KEY_REFUSED
                    // 409 is a full list, which still takes news of the books on it.
                    400, 409, 413, 422 -> NearoAnswer.BOOK_REFUSED
                    else -> NearoAnswer.TRY_LATER
                }
            }
        } catch (_: IOException) {
            NearoAnswer.TRY_LATER
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}
