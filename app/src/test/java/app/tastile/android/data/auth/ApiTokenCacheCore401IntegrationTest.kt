package app.tastile.android.data.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tastile.android.data.api.TokenRefresher
import app.tastile.android.data.api.V1ApiClient
import app.tastile.android.data.api.V1Error
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dagger.Lazy
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end coverage of the android#92 contract over real HTTP: the
 * production [ApiTokenCache] (real `EncryptedTokenStorage` prefs under
 * Robolectric), the production [V1ApiClient] bearer/retry path, and the
 * real `POST /api/mobile/api-token` mint call — with only the two remote
 * origins replaced by local [HttpServer] stand-ins.
 *
 * Unlike [app.tastile.android.data.api.V1ApiClient401RetryTest] (fake
 * refresher) and [ApiTokenCacheTest] (mockk'd `V1ApiClient`), this test
 * exercises the actual wiring a device uses: token mint → Core 401 →
 * discard → single-flight re-mint → exactly one retry.
 */
@RunWith(AndroidJUnit4::class)
class ApiTokenCacheCore401IntegrationTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private lateinit var coreServer: HttpServer
    private lateinit var webServer: HttpServer

    /** Authorization headers Core received, in order. */
    private val coreAuthHeaders = CopyOnWriteArrayList<String?>()
    private val coreRequestCount = AtomicInteger()

    /** Number of `POST /api/mobile/api-token` calls the web origin saw. */
    private val mintCount = AtomicInteger()

    /** Per-test responder for Core `/v1/endpoints`. */
    @Volatile
    private var coreRespond: (String?) -> Pair<Int, String> = { _ ->
        200 to EMPTY_ENDPOINT_LIST
    }

    /** Per-test responder for the web mint endpoint. */
    @Volatile
    private var mintRespond: (Int) -> Pair<Int, String> = { index ->
        200 to mintJson(index + 1)
    }

    @Before
    fun setUp() {
        EncryptedTokenStorage.apiTokenPrefs(context).edit().clear().apply()
        coreAuthHeaders.clear()
        coreRequestCount.set(0)
        mintCount.set(0)

        coreServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        coreServer.createContext("/v1/endpoints") { exchange ->
            coreRequestCount.incrementAndGet()
            val auth = exchange.requestHeaders.getFirst("Authorization")
            coreAuthHeaders += auth
            exchange.requestBody.bufferedReader().use { it.readText() }
            val (status, body) = coreRespond(auth)
            respond(exchange, status, body)
        }
        coreServer.start()

        webServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        webServer.createContext("/api/mobile/api-token") { exchange ->
            val index = mintCount.getAndIncrement()
            exchange.requestBody.bufferedReader().use { it.readText() }
            val (status, body) = mintRespond(index)
            respond(exchange, status, body)
        }
        webServer.start()
    }

    @After
    fun tearDown() {
        coreServer.stop(0)
        webServer.stop(0)
        EncryptedTokenStorage.apiTokenPrefs(context).edit().clear().apply()
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun coreUrl() = "http://127.0.0.1:${coreServer.address.port}"
    private fun webUrl() = "http://127.0.0.1:${webServer.address.port}"

    /**
     * Wires the production objects exactly as Hilt does in
     * `ApiModule`/`V1NetworkModule`: the cache mints through a
     * [V1ApiClient] pointed at the web origin, and the same client serves
     * Core reads with the cache as both token provider and refresher.
     */
    private fun wiredClient(auth: AuthRepositoryContract): V1ApiClient {
        lateinit var api: V1ApiClient
        val cache = ApiTokenCache(
            context,
            Lazy { api },
            auth,
        )
        api = V1ApiClient(
            tokenProvider = { cache.getOrMint() },
            coreUrl = coreUrl(),
            tokenRefresher = TokenRefresher { stale -> cache.refreshAfterUnauthorized(stale) },
            webBaseUrl = webUrl(),
        )
        return api
    }

    private fun fakeAuth(): AuthRepositoryContract {
        val auth = mockk<AuthRepositoryContract>(relaxed = true)
        every { auth.currentSessionToken() } returns "better-auth-session"
        return auth
    }

    @Test
    fun core401_discardsTokenRemintsAndRetriesOnce_overRealHttp() = runBlocking {
        // Core rejects the first minted token, accepts the re-minted one.
        coreRespond = { auth ->
            if (auth == "Bearer mint-1") 401 to "{}" else 200 to EMPTY_ENDPOINT_LIST
        }
        val auth = fakeAuth()
        val api = wiredClient(auth)

        val endpoints = api.listEndpoints()

        assertTrue(endpoints.isEmpty())
        // First request minted mint-1 lazily, got 401, re-minted mint-2,
        // retried once — exactly two Core hits, two mints.
        assertEquals(2, coreRequestCount.get())
        assertEquals(
            listOf("Bearer mint-1", "Bearer mint-2"),
            coreAuthHeaders.toList(),
        )
        assertEquals(2, mintCount.get())
        // The replacement token is what the cache now serves.
        assertEquals(
            "mint-2",
            EncryptedTokenStorage.apiTokenPrefs(context).getString("api_token", null),
        )
    }

    @Test
    fun core401_remintFailureGoesUnauthenticatedWithoutRetryingRequest() {
        coreRespond = { _ -> 401 to "{}" }
        // First mint succeeds; every re-mint attempt fails with a 5xx.
        mintRespond = { index ->
            if (index == 0) 200 to mintJson(1) else 500 to """{"message":"boom"}"""
        }
        val auth = fakeAuth()
        val api = wiredClient(auth)

        assertThrows(V1Error.Auth::class.java) {
            runBlocking { api.listEndpoints() }
        }

        // The original request was NOT retried (re-mint failed first).
        assertEquals(1, coreRequestCount.get())
        // Bounded round: initial mint + exactly 3 re-mint attempts.
        assertEquals(4, mintCount.get())
        verify(exactly = 1) { auth.markUnauthenticated() }
    }

    @Test
    fun core401_secondRejectionStopsAfterOneRetry_noLoop() {
        // Core rejects every token — the retried request gets a second 401
        // which must propagate as Unauthorized, never trigger another mint.
        coreRespond = { _ -> 401 to "{}" }
        val auth = fakeAuth()
        val api = wiredClient(auth)

        assertThrows(V1Error.Unauthorized::class.java) {
            runBlocking { api.listEndpoints() }
        }

        assertEquals(2, coreRequestCount.get())
        assertEquals(2, mintCount.get())
        verify(exactly = 0) { auth.markUnauthenticated() }
    }

    @Test
    fun core401_concurrentRequestsShareSingleRemint() = runBlocking {
        coreRespond = { auth ->
            if (auth == "Bearer mint-1") 401 to "{}" else 200 to EMPTY_ENDPOINT_LIST
        }
        val auth = fakeAuth()
        val api = wiredClient(auth)

        val results = coroutineScope {
            List(5) { async { api.listEndpoints() } }.awaitAll()
        }

        results.forEach { assertTrue(it.isEmpty()) }
        // However the requests interleave, the mint endpoint is hit at
        // most twice: the initial mint plus one shared re-mint.
        assertEquals(2, mintCount.get())
        // Each logical request costs at most two Core hits (401 + retry).
        assertTrue(coreRequestCount.get() in 6..10)
    }

    @Test
    fun noCore401_neverMintsMoreThanOnce() = runBlocking {
        val auth = fakeAuth()
        val api = wiredClient(auth)

        api.listEndpoints()
        api.listEndpoints()
        api.listEndpoints()

        assertEquals(1, mintCount.get())
        assertEquals(3, coreRequestCount.get())
        verify(exactly = 0) { auth.markUnauthenticated() }
    }

    private companion object {
        const val EMPTY_ENDPOINT_LIST = """{"items":[],"count":0,"next_cursor":null}"""

        fun mintJson(n: Int) =
            """{"token":"mint-$n","token_id":"tok-$n","label":"android-client"}"""
    }
}
