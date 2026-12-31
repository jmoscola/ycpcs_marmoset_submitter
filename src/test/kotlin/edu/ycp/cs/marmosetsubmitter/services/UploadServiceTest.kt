package edu.ycp.cs.marmosetsubmitter.services

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import edu.ycp.cs.marmosetsubmitter.MarmosetSubmitterBundle
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MalformedURLException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds

class UploadServiceTest : BasePlatformTestCase() {

    companion object {
        private const val TEXT_PAYLOAD = "PK-fake-zip-payload-0123456789"
    }

    private lateinit var server: HttpServer
    private lateinit var serverExecutor: ExecutorService
    private lateinit var zipFile: File
    private lateinit var baseUrl: String
    private lateinit var assignmentInfo: AssignmentInfo

    private val credentials = MarmosetCredentials("student1", "s3cret")
    private val requestCount = AtomicInteger()
    private val release = CountDownLatch(1)

    @Volatile private var capturedContentType: String? = null
    @Volatile private var capturedBody: ByteArray = ByteArray(0)
    @Volatile private var onRequest: (HttpExchange) -> Unit = { respond(it, 200) }

    override fun setUp() {
        super.setUp()
        zipFile = File.createTempFile("assign01_submission", ".zip").apply { writeText(TEXT_PAYLOAD) }
        assignmentInfo = AssignmentInfo("CS 350", "Fall", "assign01", "Fall 2026", zipFile.parentFile)

        serverExecutor = Executors.newCachedThreadPool()
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = serverExecutor
        server.createContext("/submit") { exchange ->
            try {
                requestCount.incrementAndGet()
                capturedContentType = exchange.requestHeaders.getFirst("Content-Type")
                capturedBody = exchange.requestBody.readBytes()
                onRequest(exchange)
            } catch (ignored: Exception) {
                // the client canceled or hung up; nothing to do
            } finally {
                exchange.close()
            }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}/submit"
    }

    override fun tearDown() {
        try {
            release.countDown()   // unblock any handler still waiting
            server.stop(0)
            serverExecutor.shutdownNow()
            serverExecutor.awaitTermination(5, TimeUnit.SECONDS)
            zipFile.delete()
        } finally {
            super.tearDown()
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun respond(exchange: HttpExchange, code: Int, body: String = "") {
        val bytes = body.toByteArray()
        if (bytes.isEmpty()) {
            exchange.sendResponseHeaders(code, -1)
        } else {
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    /** Blocking test-side adapter for the suspending [UploadService.upload]. */
    private fun upload(
        url: String = baseUrl,
        file: File = zipFile,
        service: UploadService = UploadService()
    ) = runBlocking {
        withTimeout(30_000.milliseconds) {
            service.upload(file, credentials, assignmentInfo, url)
        }
    }

    /**
     * Runs an upload in a coroutine that is already canceled when
     * [UploadService.upload] is entered, so the outcome does not depend on
     * thread timing. Returns true if the coroutine ended up canceled.
     */
    private fun uploadInAlreadyCanceledCoroutine(service: UploadService): Boolean = runBlocking {
        withTimeout(30_000.milliseconds) {
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().job.cancel()
                service.upload(zipFile, credentials, assignmentInfo, baseUrl)
            }
            job.join()
            // Grace period so a buggy worker would have sent its request by now.
            // This can only make a pass slightly less conclusive, never cause a failure.
            delay(300.milliseconds)
            job.isCancelled
        }
    }

    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return e
            throw e
        }
        throw AssertionError("Expected ${T::class.java.simpleName} to be thrown")
    }

    private fun assertField(body: String, name: String, value: String) {
        assertTrue("missing field $name=$value", body.contains("name=\"$name\"\r\n\r\n$value\r\n"))
    }

    /** True once [received] holds a whole HTTP request: headers plus Content-Length body bytes. */
    private fun isCompleteRequest(received: ByteArray): Boolean {
        val text = String(received, Charsets.ISO_8859_1)
        val headerEnd = text.indexOf("\r\n\r\n")
        if (headerEnd < 0) return false
        val length = Regex("(?im)^content-length:\\s*(\\d+)")
            .find(text.substring(0, headerEnd))?.groupValues?.get(1)?.toInt() ?: return false
        return received.size - (headerEnd + 4) >= length
    }

    // ── request format ───────────────────────────────────────────────────────

    fun testUploadSendsAllFormFieldsAndFile() {
        upload()

        assertEquals(1, requestCount.get())
        val contentType = capturedContentType!!
        assertTrue(contentType.startsWith("multipart/form-data; boundary="))
        val boundary = contentType.substringAfter("boundary=")
        val body = String(capturedBody, Charsets.ISO_8859_1)

        assertTrue(body.startsWith("--$boundary\r\n"))
        assertTrue(body.endsWith("\r\n--$boundary--\r\n"))
        assertField(body, "campusUID", "student1")
        assertField(body, "password", "s3cret")
        assertField(body, "semester", "Fall 2026")
        assertField(body, "courseName", "CS 350")
        assertField(body, "projectNumber", "assign01")
        assertTrue(
            body.contains(
                "name=\"submittedFiles\"; filename=\"${zipFile.name}\"\r\n" +
                        "Content-Type: application/zip\r\n\r\n$TEXT_PAYLOAD\r\n--$boundary--"
            )
        )
    }

    fun testUploadTransmitsBinaryFileBytesUnchanged() {
        // 20,000 bytes covering every byte value; spans several 8 KB read chunks
        val bytes = ByteArray(20_000) { (it % 256).toByte() }
        val binaryFile = File.createTempFile("binary", ".zip").apply { writeBytes(bytes) }
        try {
            upload(file = binaryFile)

            val boundary = capturedContentType!!.substringAfter("boundary=")
            // ISO-8859-1 maps bytes to chars 1:1, so string indices equal byte indices
            val text = String(capturedBody, Charsets.ISO_8859_1)
            val marker = "Content-Type: application/zip\r\n\r\n"
            val markerIndex = text.indexOf(marker)
            assertTrue("file part header not found", markerIndex >= 0)
            val start = markerIndex + marker.length
            val end = text.lastIndexOf("\r\n--$boundary--")
            assertTrue("closing boundary not found", end > start)

            assertTrue("file bytes were altered in transit",
                capturedBody.copyOfRange(start, end).contentEquals(bytes))
        } finally {
            binaryFile.delete()
        }
    }

    // ── HTTP error responses ─────────────────────────────────────────────────

    fun testUploadThrowsUploadExceptionOn403() {
        onRequest = { respond(it, 403, "Forbidden") }
        val error = expectThrows<UploadException> { upload() }

        assertEquals(403, error.responseCode)
        assertTrue(error.message!!.contains(credentials.username))
    }

    fun testUploadThrowsUploadExceptionOn404() {
        onRequest = { respond(it, 404, "Not Found") }
        val error = expectThrows<UploadException> { upload() }

        assertEquals(404, error.responseCode)
        assertTrue(error.message!!.contains(assignmentInfo.semester))
        assertTrue(error.message!!.contains(assignmentInfo.courseName))
        assertTrue(error.message!!.contains(assignmentInfo.projectNumber))
    }

    fun testUploadExceptionMessageIncludesServerResponseBody() {
        onRequest = { respond(it, 500, "database exploded") }
        val e = expectThrows<UploadException> { upload() }
        assertEquals(500, e.responseCode)
        assertTrue(e.message!!.contains("database exploded"))
    }

    fun testUploadExceptionFallsBackToDefaultMessageWhenServerSendsNoBody() {
        onRequest = { respond(it, 500) }
        val e = expectThrows<UploadException> { upload() }
        assertEquals(500, e.responseCode)
        assertTrue(e.message!!.contains(MarmosetSubmitterBundle.message("uploadService.error.noMessage")))
    }

    // ── connectivity and I/O failures ────────────────────────────────────────

    fun testUploadThrowsMalformedURLExceptionForUnknownProtocol() {
        expectThrows<MalformedURLException> { upload(url = "foo://bar") }
    }

    fun testUploadReportsConnectionFailureWithUploadException() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val error = expectThrows<UploadException> { upload(url = "http://127.0.0.1:$closedPort/submit") }

        assertTrue(error.cause is ConnectException)
        assertTrue(error.message!!.contains("Could not connect to the Marmoset server"))
    }

    fun testUploadReportsUnknownHostWithUploadException() {
        val error = expectThrows<UploadException> { upload(url = "http://marmoset-submit-test.invalid/submit") }

        assertTrue(error.cause is UnknownHostException)
        assertTrue(error.message!!.contains("Could not resolve the Marmoset server address"))
    }

    fun testUploadFailsWhenZipFileIsMissingAndSendsNothing() {
        zipFile.delete()
        expectThrows<FileNotFoundException> { upload() }
        assertEquals(0, requestCount.get())
    }

    fun testUploadTimesOutWhenServerDoesNotRespond() {
        onRequest = { release.await(10, TimeUnit.SECONDS); respond(it, 200) }
        val error = expectThrows<UploadException> { upload(service = UploadService(readTimeoutMs = 500)) }

        assertTrue(error.cause is SocketTimeoutException)
        assertTrue(error.message!!.contains(MarmosetSubmitterBundle.message("uploadService.error.timeout")))
    }

    // ── coroutine behavior and cancellation ──────────────────────────────────

    fun testUploadSuspendsInsteadOfBlockingTheCallingThread() {
        onRequest = {
            release.await(10, TimeUnit.SECONDS)   // the "server" never answers
            respond(it, 200)
        }
        val ticks = AtomicInteger()

        runBlocking {
            withTimeout(30_000.milliseconds) {
                val upload = launch { UploadService().upload(zipFile, credentials, assignmentInfo, baseUrl) }
                val ticker = launch { repeat(5) { delay(50.milliseconds); ticks.incrementAndGet() } }

                ticker.join()
                // The caller's event loop kept running while the upload was in flight.
                assertEquals(5, ticks.get())
                assertTrue("upload finished unexpectedly early", upload.isActive)

                upload.cancel()
                upload.join()
            }
        }
    }

    fun testCancelBeforeUploadStartsSendsNothing() {
        assertTrue(uploadInAlreadyCanceledCoroutine(UploadService()))
        assertEquals(0, requestCount.get())
    }

    fun testServiceInstanceIsReusableAfterCancellation() {
        val service = UploadService()
        assertTrue(uploadInAlreadyCanceledCoroutine(service))

        upload(service = service)

        assertEquals(1, requestCount.get())
    }

    fun testCancelAbortsInFlightRequestAndClosesTheConnection() {
        val rawServer = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val requestFullyReceived = CountDownLatch(1)
        val connectionClosed = CountDownLatch(1)

        val serverThread = thread(isDaemon = true, name = "raw-hanging-server") {
            try {
                rawServer.accept().use { socket ->
                    val input = socket.getInputStream()
                    val received = ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (!isCompleteRequest(received.toByteArray())) {
                        val n = input.read(buffer)
                        if (n < 0) return@thread
                        received.write(buffer, 0, n)
                    }
                    requestFullyReceived.countDown()
                    // The client now waits for a response that never comes.
                    // Block until it hangs up (EOF) or the connection resets.
                    try {
                        while (input.read() != -1) { /* discard */ }
                    } catch (ignored: IOException) {
                    }
                }
            } catch (ignored: IOException) {
            } finally {
                connectionClosed.countDown()
            }
        }

        try {
            val url = "http://127.0.0.1:${rawServer.localPort}/submit"

            runBlocking {
                withTimeout(30_000.milliseconds) {
                    val job = launch { UploadService().upload(zipFile, credentials, assignmentInfo, url) }

                    // wait off the event loop so the launched upload can run
                    withContext(Dispatchers.IO) {
                        assertTrue(
                            "server never received the full request",
                            requestFullyReceived.await(5, TimeUnit.SECONDS)
                        )
                    }

                    job.cancel()
                    withTimeout(5_000.milliseconds) { job.join() }
                    assertTrue(job.isCancelled)
                }
            }

            assertTrue(
                "canceling the upload did not close the connection",
                connectionClosed.await(5, TimeUnit.SECONDS)
            )
        } finally {
            rawServer.close()
            serverThread.join(5_000)
        }
    }
}