package com.jmreader.data.page

import android.content.SharedPreferences
import com.jmreader.core.JmConfig
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ImageHostManagerTest {
    private val values = ConcurrentHashMap<String, Any>()
    private val prefs = Proxy.newProxyInstance(javaClass.classLoader,
        arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java)) { self, method, args ->
        when (method.name) {
            "edit" -> self
            "apply" -> null
            "contains" -> values.containsKey(args[0])
            "getInt", "getString", "getBoolean", "getLong" -> values[args[0]] ?: args[1]
            "putInt", "putString", "putBoolean", "putLong" -> {
                values[args[0] as String] = args[1]
                self
            }
            else -> error(method.name)
        }
    } as SharedPreferences
    private val started = CompletableDeferred<Unit>()
    private val release = CountDownLatch(1)
    private val calls = AtomicInteger()
    @Volatile private var status = 200
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        calls.incrementAndGet()
        started.complete(Unit)
        check(release.await(5, TimeUnit.SECONDS))
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(status).message("test").body("".toResponseBody()).build()
    }.build()
    private val hosts = ImageHostManager(prefs, client)
    private val url = "https://example.org/a%2Fb.webp?k=1%26v"
    @After fun close() {
        release.countDown()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test fun lateAutoCannotReplaceManualChoice() = runBlocking {
        val job = launch { hosts.maybeAutoBenchmark(url) }
        withTimeout(4000) { started.await() }
        hosts.imageShard = 2
        release.countDown()
        job.join()
        assertEquals(2, hosts.imageShard)
        assertFalse(values.containsKey("auto_bench_at"))
        assertTrue(hosts.rewrite(url).endsWith("/a%2Fb.webp?k=1%26v"))
    }

    @Test fun offlineAndFailedProbesDoNotSpendCooldown() = runBlocking {
        release.countDown()
        hosts.maybeAutoBenchmark("local://page/1")
        assertEquals(0, calls.get())
        status = 500
        hosts.maybeAutoBenchmark(url)
        assertFalse(values.containsKey("auto_bench_at"))
        status = 200
        hosts.maybeAutoBenchmark(url)
        assertEquals(JmConfig.IMAGE_SHARD_AUTO, hosts.imageShard)
        assertNotEquals(url, hosts.rewrite(url))
        val attempts = calls.get()
        hosts.maybeAutoBenchmark(url)
        assertEquals(attempts, calls.get())
    }
}
