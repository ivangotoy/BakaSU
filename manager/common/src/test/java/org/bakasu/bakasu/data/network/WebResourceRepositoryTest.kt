package org.bakasu.bakasu.data.network

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy as JavaProxy
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.bakasu.bakasu.data.AppSettingsRepository
import org.bakasu.bakasu.domain.model.DocumentPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WebResourceRepositoryTest {
    private val dir: File = Files.createTempDirectory("web-resource-test").toFile()
    private val job = SupervisorJob()
    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
    private val server = ServerSocket(0, 10, loopback)

    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = JavaProxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getAll" -> emptyMap<String, Any>()
                "contains" -> false
                else -> null
            }
        } as SharedPreferences
    }

    @After
    fun tearDown() {
        server.close()
        runBlocking { job.cancelAndJoin() }
        dir.deleteRecursively()
    }

    // every name has a private address: the one of this computer
    private fun load(url: String, vararg systemProxies: Proxy) = WebResourceRepository(
        HttpClientProvider(
            OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, loopback.address))
                })
                .proxySelector(object : ProxySelector() {
                    override fun select(uri: URI?) = systemProxies.toList()
                    override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
                })
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
            AppSettingsRepository(context, CoroutineScope(job + Dispatchers.Default)),
        ),
    ).load(url, "GET", emptyMap(), DocumentPolicy.PublicHttps())

    private fun httpProxy(host: String, port: Int) = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))

    private fun assertNobodyConnected() {
        server.soTimeout = 200
        assertThrows(SocketTimeoutException::class.java) { server.accept() }
    }

    // Android names the proxy of a PAC file "localhost"; other proxies are names of the local network
    @Test(timeout = 30_000)
    fun systemProxyWithAPrivateAddressIsAsked() {
        for (host in listOf("127.0.0.1", "localhost", "proxy.example")) {
            var asked: String? = null
            val proxy = thread {
                runCatching {
                    server.accept().use {
                        asked = it.getInputStream().bufferedReader().readLine()
                        it.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    }
                }
            }
            assertNull(load("https://example.org/logo.png", httpProxy(host, server.localPort)))
            proxy.join(2_000)
            assertEquals(host, "CONNECT example.org:443 HTTP/1.1", asked)
        }
    }

    @Test(timeout = 30_000)
    fun targetWithAPrivateAddressIsNotContacted() {
        assertNull(load("https://example.org:${server.localPort}/logo.png", Proxy.NO_PROXY))
        assertNobodyConnected()
    }

    // the system may allow the direct way when its proxy does not answer
    @Test(timeout = 30_000)
    fun targetWithAPrivateAddressIsNotContactedPastADeadProxy() {
        val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
        for (host in listOf("127.0.0.1", "localhost")) {
            assertNull(load("https://example.org:${server.localPort}/logo.png", httpProxy(host, closedPort), Proxy.NO_PROXY))
            assertNobodyConnected()
        }
    }
}
