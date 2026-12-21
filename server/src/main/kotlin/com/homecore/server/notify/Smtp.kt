package com.homecore.server.notify

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Connection security of an SMTP server. */
enum class SmtpSecurity { STARTTLS, SSL, NONE }

class SmtpException(message: String) : Exception(message)

data class SmtpSettings(
    val host: String,
    val port: Int,
    val security: SmtpSecurity = SmtpSecurity.STARTTLS,
    val username: String? = null,
    val password: String? = null,
    val from: String,
    val to: List<String>,
    val timeoutMs: Int = 15_000,
    /** Name announced in EHLO. */
    val clientName: String = "homecore",
)

/**
 * A minimal SMTP submission client over plain sockets (no javax.mail): EHLO, STARTTLS (or implicit TLS), AUTH PLAIN / LOGIN,
 * MAIL FROM, RCPT TO, DATA. Rules that keep credentials safe: the certificate and host name are verified; with `STARTTLS` the
 * mail and the password are only sent once the upgrade succeeded (a server that does not offer it is refused, never downgraded);
 * AUTH over an unencrypted connection is refused unless the server is on loopback. Addresses and the subject may not contain
 * line breaks (header injection). The body goes out as UTF-8 base64, so dot-stuffing and long lines are not an issue.
 * Errors name the SMTP step and code only, never the password.
 */
object SmtpClient {
    fun send(settings: SmtpSettings, subject: String, body: String, now: ZonedDateTime = ZonedDateTime.now(ZoneOffset.UTC)) {
        val addresses = listOf(settings.from) + settings.to
        if (settings.to.isEmpty()) throw SmtpException("No recipient configured")
        addresses.forEach { a -> if (!ADDRESS.matches(a)) throw SmtpException("Invalid e-mail address") }
        if (subject.any { it == '\r' || it == '\n' }) throw SmtpException("The subject may not contain line breaks")
        val loopback = runCatching { InetAddress.getByName(settings.host).isLoopbackAddress }.getOrDefault(false)
        if (settings.username != null && settings.security == SmtpSecurity.NONE && !loopback) {
            throw SmtpException("Refusing to send credentials without TLS (use STARTTLS or SSL)")
        }
        var socket: Socket = Socket()
        try {
            socket.connect(InetSocketAddress(settings.host, settings.port), settings.timeoutMs)
            socket.soTimeout = settings.timeoutMs
            if (settings.security == SmtpSecurity.SSL) socket = upgrade(socket, settings)
            var session = Session(socket)
            session.expect(220, "greeting")
            var ehlo = session.command("EHLO ${settings.clientName}", 250)
            if (settings.security == SmtpSecurity.STARTTLS) {
                if (ehlo.none { it.equals("STARTTLS", ignoreCase = true) }) throw SmtpException("The server does not offer STARTTLS; nothing was sent")
                session.command("STARTTLS", 220)
                socket = upgrade(socket, settings)
                session = Session(socket)
                ehlo = session.command("EHLO ${settings.clientName}", 250)
            }
            val encrypted = settings.security != SmtpSecurity.NONE
            if (settings.username != null) {
                if (!encrypted && !loopback) throw SmtpException("Refusing to send credentials without TLS")
                val mechs = ehlo.firstOrNull { it.startsWith("AUTH", ignoreCase = true) }?.uppercase().orEmpty()
                val user = settings.username
                val pass = settings.password.orEmpty()
                if ("PLAIN" in mechs || mechs.isEmpty()) {
                    val token = Base64.getEncoder().encodeToString("\u0000$user\u0000$pass".toByteArray(StandardCharsets.UTF_8))
                    session.command("AUTH PLAIN $token", 235, secret = true)
                } else if ("LOGIN" in mechs) {
                    session.command("AUTH LOGIN", 334)
                    session.command(Base64.getEncoder().encodeToString(user.toByteArray()), 334, secret = true)
                    session.command(Base64.getEncoder().encodeToString(pass.toByteArray()), 235, secret = true)
                } else throw SmtpException("The server offers no supported login method")
            }
            session.command("MAIL FROM:<${settings.from}>", 250)
            settings.to.forEach { session.command("RCPT TO:<$it>", 250, 251) }
            session.command("DATA", 354)
            session.raw(message(settings, subject, body, now))
            session.expect(250, "message")
            runCatching { session.command("QUIT", 221) }
        } catch (e: SmtpException) {
            throw e
        } catch (e: javax.net.ssl.SSLException) {
            throw SmtpException("TLS failed: ${e.javaClass.simpleName}")
        } catch (e: java.io.IOException) {
            throw SmtpException("Could not talk to ${settings.host}:${settings.port} (${e.javaClass.simpleName})")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun upgrade(plain: Socket, s: SmtpSettings): Socket {
        val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, s.host, s.port, true) as SSLSocket
        ssl.sslParameters = SSLParameters().apply {
            endpointIdentificationAlgorithm = "HTTPS"
            protocols = arrayOf("TLSv1.3", "TLSv1.2")
        }
        ssl.soTimeout = s.timeoutMs
        ssl.startHandshake()
        return ssl
    }

    private class Session(socket: Socket) {
        private val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
        private val out: OutputStream = socket.getOutputStream()

        /** Reads one (possibly multi-line) reply: its code and the text of each line. */
        fun reply(): Pair<Int, List<String>> {
            val lines = ArrayList<String>()
            while (true) {
                val line = reader.readLine() ?: throw SmtpException("The server closed the connection")
                if (line.length < 3) throw SmtpException("Unexpected reply from the server")
                val code = line.substring(0, 3).toIntOrNull() ?: throw SmtpException("Unexpected reply from the server")
                lines += line.drop(4)
                if (line.length == 3 || line[3] != '-') return code to lines
            }
        }

        fun expect(code: Int, what: String): List<String> = expectAny(intArrayOf(code), what)

        fun expectAny(codes: IntArray, what: String = "reply"): List<String> {
            val (code, lines) = reply()
            if (code !in codes) throw SmtpException("SMTP $what: the server answered $code")
            return lines
        }

        fun command(line: String, vararg codes: Int, secret: Boolean = false): List<String> {
            out.write((line + "\r\n").toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            val (code, lines) = reply()
            if (code !in codes) throw SmtpException("SMTP ${if (secret) "login" else line.substringBefore(' ')}: the server answered $code")
            return lines
        }

        fun raw(text: String) {
            out.write(text.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
        }
    }

    internal fun message(s: SmtpSettings, subject: String, body: String, now: ZonedDateTime): String {
        val b64 = Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(body.toByteArray(StandardCharsets.UTF_8))
        val encodedSubject = if (subject.all { it.code in 32..126 }) subject else "=?UTF-8?B?" + Base64.getEncoder().encodeToString(subject.toByteArray(StandardCharsets.UTF_8)) + "?="
        return buildString {
            append("From: ${s.from}\r\n")
            append("To: ${s.to.joinToString(", ")}\r\n")
            append("Subject: $encodedSubject\r\n")
            append("Date: ${DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.ENGLISH).format(now)}\r\n")
            append("Message-ID: <${UUID.randomUUID()}@homecore>\r\n")
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Transfer-Encoding: base64\r\n")
            append("\r\n")
            append(b64).append("\r\n")
            append(".\r\n")
        }
    }

    private val ADDRESS = Regex("[A-Za-z0-9._%+\\-']{1,64}@[A-Za-z0-9.\\-]{1,255}")
}
