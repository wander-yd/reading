package com.chmouel.liseur.data.nearo

import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.ReadingProgress
import com.chmouel.liseur.data.security.SecretCipher
import com.chmouel.liseur.domain.FinishedOverride
import com.chmouel.liseur.tts.ApiKeyStore
import java.io.File
import java.time.Instant
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(sdk = [35], application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class NearoReadingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer()
    private val cipher = SecretCipher("test").apply {
        keyForTesting = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
    private val books = mutableMapOf<String, Book>()
    private val rows = mutableMapOf<String, ReadingProgress>()
    private var clock = 1_000_000L

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun nearo() = NearoReading(
        keys = ApiKeyStore(File(folder.root, "nearo-key"), cipher),
        ledgerFile = File(folder.root, "nearo-reading.json"),
        progress = { rows.values.toList() },
        book = books::get,
        fileHash = { "hash-of-${it.url}" },
        defaultUrl = server.url("/api/reading").toString(),
        now = { clock },
    )

    private fun answer(code: Int) = server.enqueue(MockResponse(code = code))

    private fun shelve(url: String, title: String, hiddenAt: Long? = null) {
        books[url] = Book(
            url = url, title = title, author = "Author", coverPath = null, source = null,
            addedAt = 0, lastOpenedAt = null, hiddenAt = hiddenAt,
        )
    }

    private fun read(url: String, progression: Double, at: Long, override: FinishedOverride = FinishedOverride.NONE) {
        rows[url] = ReadingProgress(
            bookUrl = url, locatorJson = """{"text":"a private passage"}""", totalProgression = progression,
            updatedAt = at, finishedOverride = override.ordinal,
        )
    }

    /** A connected app, its check of the key already answered. */
    private suspend fun connected(): NearoReading = nearo().also {
        answer(200)
        it.connect("nearo-read-key")
        assertEquals("""{"books":[]}""", server.takeRequest().body!!.utf8())
    }

    @Test
    fun `sends only the agreed fields, with the key`() = runBlocking {
        val nearo = connected()
        shelve("a", "Dune")
        read("a", 0.429, at = clock + 5)
        answer(200)

        assertFalse(nearo.sendPending())

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/api/reading", request.url.encodedPath)
        assertEquals("Bearer nearo-read-key", request.headers["Authorization"])
        assertEquals("application/json", request.headers["Content-Type"])
        val sent = JSONObject(request.body!!.utf8()).getJSONArray("books").getJSONObject(0)
        assertEquals(setOf("id", "title", "author", "percent", "lastRead", "finished"), sent.keys().asSequence().toSet())
        assertEquals("hash-of-a", sent.getString("id"))
        assertEquals("Dune", sent.getString("title"))
        assertEquals("Author", sent.getString("author"))
        assertEquals(42, sent.getInt("percent"))
        assertEquals(Instant.ofEpochMilli(clock + 5).toString(), sent.getString("lastRead"))
        assertFalse(sent.getBoolean("finished"))
        assertEquals(clock, nearo.status.value.lastSentAt)
    }

    @Test
    fun `does not repeat what was accepted, even after a restart`() = runBlocking {
        val nearo = connected()
        shelve("a", "Dune")
        read("a", 0.4, at = clock + 5)
        answer(200)
        nearo.sendPending()

        nearo().sendPending()
        assertEquals(2, server.requestCount)

        read("a", 0.4, at = clock + 5, override = FinishedOverride.FINISHED)
        answer(200)
        nearo().sendPending()
        server.takeRequest()
        val sent = JSONObject(server.takeRequest().body!!.utf8()).getJSONArray("books").getJSONObject(0)
        assertTrue(sent.getBoolean("finished"))
    }

    @Test
    fun `reading done before connecting and hidden books stay on the phone`() = runBlocking {
        val nearo = connected()
        shelve("old", "Old")
        shelve("hidden", "Hidden", hiddenAt = 1)
        read("old", 0.9, at = clock - 1)
        read("hidden", 0.5, at = clock + 1)

        assertFalse(nearo.sendPending())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `what could not be sent goes out later`() = runBlocking {
        val nearo = connected()
        shelve("a", "Dune")
        read("a", 0.4, at = clock + 5)
        answer(503)
        assertTrue(nearo.sendPending())
        assertTrue(nearo.status.value.waiting)
        server.takeRequest()

        read("a", 0.5, at = clock + 9)
        answer(200)
        assertFalse(nearo().sendPending())
        val sent = JSONObject(server.takeRequest().body!!.utf8()).getJSONArray("books").getJSONObject(0)
        assertEquals(50, sent.getInt("percent"))
        assertFalse(nearo().status.value.waiting)
    }

    @Test
    fun `an unreachable server means trying again`() = runBlocking {
        val nearo = connected()
        shelve("a", "Dune")
        read("a", 0.4, at = clock + 5)
        server.close()
        assertTrue(nearo.sendPending())
    }

    @Test
    fun `one refused book does not hold up the others`() = runBlocking {
        val nearo = connected()
        shelve("a", "Dune")
        shelve("b", "Emma")
        read("a", 0.4, at = clock + 5)
        read("b", 0.6, at = clock + 6)
        answer(409)
        answer(200)
        assertFalse(nearo.sendPending())
        assertEquals(3, server.requestCount)
        assertTrue(nearo.status.value.waiting)
    }

    @Test
    fun `a cancelled key stops the retries and asks for a new one`() = runBlocking {
        val nearo = connected()
        shelve("a", "Dune")
        read("a", 0.4, at = clock + 5)
        answer(401)
        assertFalse(nearo.sendPending())
        assertTrue(nearo.status.value.keyRefused)
    }

    @Test
    fun `a wrong key is noticed when it is pasted`() = runBlocking {
        val nearo = nearo()
        answer(403)
        nearo.connect("nearo-read-key")
        assertTrue(nearo.status.value.keyRefused)
    }

    @Test
    fun `the key is not followed to another address`() = runBlocking {
        val nearo = connected()
        shelve("a", "Dune")
        read("a", 0.4, at = clock + 5)
        server.enqueue(MockResponse.Builder().code(308).addHeader("Location", server.url("/elsewhere").toString()).build())
        assertTrue(nearo.sendPending())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `disconnecting forgets the key and stops sending`() = runBlocking {
        val nearo = connected()
        nearo.disconnect()
        shelve("a", "Dune")
        read("a", 0.4, at = clock + 5)
        assertFalse(nearo.sendPending())
        assertEquals(1, server.requestCount)
        assertEquals(NearoStatus(), nearo().status.value)
        assertEquals(emptyList<String>(), folder.root.list()!!.toList())
    }

    @Test
    fun `reads a key, or an address and a key`() {
        val home = "https://nearo.example/api/reading"
        assertEquals(home, NearoTarget.parse(" nearo-read-k1 \n", home)!!.url.toString())
        assertEquals("nearo-read-k1", NearoTarget.parse(" nearo-read-k1 \n", home)!!.key)
        assertEquals("other.example", NearoTarget.parse("https://other.example/x nearo-read-k2", home)!!.url.host)
        assertNotNull(NearoTarget.parse("http://10.0.2.2:8099/api/reading nearo-read-k2", home))
        assertNull(NearoTarget.parse("http://other.example/x nearo-read-k2", home))
        assertNull(NearoTarget.parse("https://other.example/x", home))
        assertNull(NearoTarget.parse("nearo-read-金鑰", home))
        assertNull(NearoTarget.parse("another-token", home))
        assertNull(NearoTarget.parse("nearo-read-", home))
        assertNull(NearoTarget.parse("", home))
    }
}
