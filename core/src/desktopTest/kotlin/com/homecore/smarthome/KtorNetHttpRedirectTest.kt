package com.homecore.smarthome

import com.homecore.smarthome.integration.net.KtorNetHttp
import com.homecore.smarthome.integration.net.NetHttpException
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Real sockets: the client must not follow redirects itself and must drop credentials on the hops it follows by hand. */
class KtorNetHttpRedirectTest {
    private class Server(private val handler: (path: String, headers: Map<String, String>) -> String) : AutoCloseable {
        val socket = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val seen: MutableList<Pair<String, Map<String, String>>> = Collections.synchronizedList(mutableListOf())
        private val t = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val c = try { socket.accept() } catch (e: Exception) { break }
                c.use {
                    val r = it.getInputStream().bufferedReader()
                    val path = r.readLine().split(' ')[1]
                    val h = HashMap<String, String>()
                    while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break; h[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim() }
                    seen += path to h
                    it.getOutputStream().write(handler(path, h).toByteArray()); it.getOutputStream().flush()
                }
            }
        }
        val port get() = socket.localPort
        override fun close() { socket.close() }
    }

    private fun ok(body: String) = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
    private fun redirect(to: String) = "HTTP/1.1 302 Found\r\nLocation: $to\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

    @Test fun sameOriginRedirectIsFollowedWithoutCredentials() = runBlocking {
        Server { path, _ -> if (path == "/a") redirect("/b") else ok("done") }.use { s ->
            val http = KtorNetHttp(HttpClient(CIO), ownsClient = true)
            val r = http.request("GET", "http://127.0.0.1:${s.port}/a", mapOf("Authorization" to "Basic secret", "hue-application-key" to "k", "Accept" to "*/*"))
            assertEquals("done", r.body)
            assertEquals(2, s.seen.size)
            val (_, second) = s.seen[1]
            assertTrue("authorization" !in second && "hue-application-key" !in second, second.toString())
            assertEquals("*/*", second["accept"])
            assertEquals("Basic secret", s.seen[0].second["authorization"])
            http.close()
        }
    }

    @Test fun otherOriginRedirectIsRefusedAndNeverRequested() = runBlocking {
        Server { _, _ -> ok("secret page") }.use { target ->
            Server { _, _ -> redirect("http://127.0.0.1:${target.port}/x") }.use { s ->
                val http = KtorNetHttp(HttpClient(CIO), ownsClient = true)
                assertFailsWith<NetHttpException> { http.request("GET", "http://127.0.0.1:${s.port}/a", mapOf("Authorization" to "Basic secret")) }
                assertEquals(0, target.seen.size)
                http.close()
            }
        }
    }

    @Test fun perCallTimeoutIsHonoured() = runBlocking {
        Server { _, _ -> Thread.sleep(3_000); ok("late") }.use { s ->
            val http = KtorNetHttp(HttpClient(CIO), ownsClient = true)
            val t0 = System.currentTimeMillis()
            assertFailsWith<NetHttpException> { http.request("GET", "http://127.0.0.1:${s.port}/", timeoutMs = 400) }
            assertTrue(System.currentTimeMillis() - t0 < 2_500)
            http.close()
        }
    }
}
