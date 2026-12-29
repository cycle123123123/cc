package com.jmreader.data.net

import com.jmreader.core.TtlCache
import com.jmreader.data.local.*
import com.jmreader.data.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class RecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun expiredProfileStillConstrainsRenewalIdentity() {
        val legacy = "uid=42;username=reader;email=;favorites=0;level=1"
        assertEquals("42", credentialOwner(null, legacy))
        assertEquals("42", credentialOwner("42", null))
        assertNull(credentialOwner("12", legacy))
        assertNull(credentialOwner(null, null))
        assertNull(credentialOwner("42", "malformed"))
    }

    @Test fun concurrentRenewalsShareOneCommit() = runTest {
        val gate = LoginGate(backgroundScope)
        val token = gate.generation()
        var requests = 0
        var writes = 0
        val release = CompletableDeferred<Unit>()
        val calls = List(8) {
            async(start = CoroutineStart.UNDISPATCHED) {
                gate.renew(token, 0) {
                    requests++
                    release.await()
                    return@renew { writes++ }
                }
            }
        }
        release.complete(Unit)
        assertTrue(calls.awaitAll().all { it })
        assertTrue(gate.renew(token, 0) { error("late 401 must share the new revision") })
        assertEquals(1, requests)
        assertEquals(1, writes)
    }

    @Test fun logoutAndReloginRejectLateWritesEvenFromNonCancellableIO() = runTest {
        val gate = LoginGate(backgroundScope)
        val token = gate.generation()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        val call = async {
            gate.renew(token, 0) {
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                return@renew { writes++ }
            }
        }
        started.await()
        val first = gate.switch(true)
        gate.switch(false)
        gate.finish(first) { writes++ }
        release.complete(Unit)
        call.join()
        assertTrue(call.isCancelled)
        assertEquals(0, writes)
    }

    @Test fun emptyLogoutAndInterruptedBody() = runBlocking {
        var logout: Request? = null
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = if (request.method == "POST") {
                logout = request
                "".toResponseBody()
            } else object : ResponseBody() {
                override fun contentType(): MediaType? = null
                override fun contentLength() = 9L
                override fun source() = object : ForwardingSource(Buffer()) {
                    override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("disconnect")
                }.buffer()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
        }.build()
        try {
            val jm = JmHttp(http, Json)
            assertTrue(jm.postRaw("https://example.org/", "logout", emptyMap(), AuthHeaders("before", "session")))
            assertEquals("Bearer before", logout?.header("Authorization"))
            assertEquals("AVS=session", logout?.header("Cookie"))
            assertEquals(0L, logout?.body?.contentLength())
            assertTrue(logout?.body?.isOneShot() == true)
            jm.postRaw("https://example.org/", "favorite", mapOf("aid" to "1"), AuthHeaders())
            assertTrue(logout?.body?.isOneShot() == true)
            assertTrue(logout!!.body!!.contentLength() > 0L)
            val failure = runCatching { jm.bytes("https://example.org/page") }.exceptionOrNull()
            assertTrue(failure is JmException.Network && failure.cause is IOException)
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    private class Source(var result: ComicRead = ComicRead()) : ApiFetcher {
        var calls = 0
        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> fetch(path: String, params: Map<String, String>, deserializer: DeserializationStrategy<T>): T {
            calls++
            return result as T
        }
    }

    @Test fun malformedChaptersNeverPoisonRetry() = runTest {
        val source = Source()
        val api = CatalogApi(source, TtlCache(1, 10000), TtlCache(1, 10000), HomeCache(temporary.root, Json))
        val page = PageImage(1, "https://example.org/1.jpg")
        for (images in listOf(emptyList(), listOf(page, page), listOf(page.copy(page = 2)),
            listOf(page.copy(image = "local://wrong")), listOf(page.copy(image = "")))) {
            source.result = ComicRead(images = images)
            assertTrue(runCatching { api.comicRead(9) }.exceptionOrNull() is JmException)
        }
        source.result = ComicRead(images = listOf(page.copy(page = 2), page))
        assertEquals(9L, api.comicRead(9).id)
        assertEquals(2, api.comicRead(9).totalPage)
        assertEquals(page, api.comicRead(9).images.first())
        assertEquals(6, source.calls)
    }

    @Test fun writesRequireBusinessConfirmation() = runTest {
        var body = """{"status":"no","type":"add"}"""
        val api = AccountApi(Source(), { _, _ -> body }, { _, _ -> true }, Json { ignoreUnknownKeys = true })
        assertTrue(runCatching { api.addFavoriteFolder("test") }.isFailure)
        assertTrue(runCatching { api.toggleLike(1) }.isFailure)
        body = """{"status":"ok","type":"unknown"}"""
        assertTrue(runCatching { api.toggleFavorite(1) }.isFailure)
        body = """{"status":"ok","type":"remove"}"""
        assertEquals("remove", api.toggleFavorite(1).type)
    }

    @Test fun profileRoundTripExcludesSecrets() {
        val m = Member(uid = "12", username = "a;uid=13", email = "a@b", jwttoken = "sensitive", s = "secret")
        val encoded = memberJson(m)
        assertFalse(encoded.contains("sensitive") || encoded.contains("secret"))
        assertEquals(m.copy(jwttoken = "", s = ""), decodeProfile(encoded))
        assertEquals("12", decodeProfile("uid=12;username=a;email=b;favorites=1;level=0")?.uid)
    }

    @Test fun originsAreBareHttpsHostsOnly() {
        assertEquals("https://example.org", validOrigin("https://example.org/"))
        for (bad in listOf("http://example.org","https://127.0.0.1","https://x@y.net","https://host.net:8443",
            "https://host.net?a","https://host.net/path","https://localhost")) assertNull(bad, validOrigin(bad))
    }

    @Test fun untrustedDynamicDomainsCannotReceiveCredentials() {
        assertNull(apiOrigin("https://www.cdnbtd.cc.evil.example"))
        assertNull(apiOrigin("https://evil.example"))
        assertNotNull(apiOrigin("https://www.cdnbtd.cc/"))
        assertNotNull(imageOrigin("https://cdn-msp3.jmapiproxy3.cc/"))
        assertNull(imageOrigin("https://cdn-msp3.jmapiproxy3.cc.evil.example"))
    }
}
