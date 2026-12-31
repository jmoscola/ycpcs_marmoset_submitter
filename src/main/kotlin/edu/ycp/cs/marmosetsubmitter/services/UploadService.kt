
package edu.ycp.cs.marmosetsubmitter.services

import edu.ycp.cs.marmosetsubmitter.MarmosetSubmitterBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.annotations.NonNls
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Service that uploads a student's submission zip file to the Marmoset
 * submission server via an HTTP multipart/form-data POST request. The
 * request mimics the following curl command:
 * ```
 * curl -F 'submittedFiles=@solution.zip'
 *      -F 'campusUID=username'
 *      -F 'password=password'
 *      -F 'semester=Fall 2026'
 *      -F 'courseName=CS 350'
 *      -F 'projectNumber=assign01'
 *      https://cs.ycp.edu/marmoset/bluej/SubmitProjectViaBlueJSubmitter
 * ```
 *
 * @see UploadException
 */
class UploadService(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 15_000
) {
    companion object {
        @NonNls private const val BOUNDARY = "----UploaderBoundary"
        @NonNls private const val CRLF = "\r\n"
    }

    /**
     * Uploads the specified zip file to the Marmoset submission server.
     *
     * This is the suspending entry point for the upload operation. It dispatches the
     * blocking HTTP request to [Dispatchers.IO] so that the calling coroutine is
     * suspended while the upload takes place, rather than blocking its thread.
     *
     * The method also monitors coroutine cancellation. If the calling coroutine is
     * canceled, it attempts to disconnect the active HTTP connection and stop the
     * upload.
     *
     * The actual HTTP request is performed by [uploadBlocking].
     *
     * @param zipFile        The zip file to upload.
     * @param credentials    A [MarmosetCredentials] containing the student's
     *                       Marmoset campus UID and password.
     * @param assignmentInfo The parsed assignment info containing the course
     *                       name, project number, and semester.
     * @param submissionUrl  The URL of the Marmoset submission server,
     *                       sourced from the project configuration file.
     *
     * @throws UploadException       if the server returns a non-2xx response or a network failure occurs.
     * @throws CancellationException if the upload is canceled through coroutine cancellation.
     * @throws IOException           if the archive file cannot be opened.
     * @throws URISyntaxException    if [submissionUrl] is not a valid URI.
     * @throws MalformedURLException if the URI cannot be converted to a URL.
     */
    suspend fun upload(
        zipFile: File,
        credentials: MarmosetCredentials,
        assignmentInfo: AssignmentInfo,
        submissionUrl: String
    ) {
        // create a local references for the connection that will be created in uploadBlocking
        // useful so that the HTTP connection can be disconnected if the user cancels the upload
        // prior to completion; the uploadBlocking thread will assign this value upon creating the
        // actual connection
        val activeConnection = AtomicReference<HttpURLConnection?>(null)

        suspendCancellableCoroutine { continuation ->  // create a continuation

            // disconnect the active HTTP connection (if it exists) if the coroutine is canceled
            continuation.invokeOnCancellation {
                activeConnection.getAndSet(null)?.disconnect()
            }

            Dispatchers.IO.dispatch(  // schedule and run the blocking upload on a separate thread
                continuation.context,
                Runnable {
                    try {
                        uploadBlocking(
                            zipFile          = zipFile,
                            credentials      = credentials,
                            assignmentInfo   = assignmentInfo,
                            submissionUrl    = submissionUrl,
                            activeConnection = activeConnection,
                            isActive         = { continuation.isActive }
                        )
                        continuation.resume(Unit)  // resume continuation
                    } catch (t: Throwable) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(t)
                        }
                    }
                }
            )
        }
    }

    /**
     * Performs the blocking HTTP operation that uploads a zip file to the
     * Marmoset server.
     *
     * This method uploads the specified zip file to the Marmoset submission
     * server using an HTTP multipart/form-data POST request. The request includes
     * the campusUID, password, semester, course name, project number, and the
     * zip file itself as form fields.
     *
     * This method performs blocking network and file I/O. It should only be
     * called from a background thread, not directly from the UI thread.
     *
     * The public suspending entry point, [upload], is responsible for dispatching
     * this method to [Dispatchers.IO] and handling the coroutine cancellation.
     *
     * The active HTTP connection is published through [activeConnection] so that
     * the cancellation handler in [upload] can attempt to disconnect it. The
     * [isActive] callback is checked throughout the operation to detect cancellation
     * between blocking operations.
     *
     * @param zipFile          The zip file to upload to the Marmoset server.
     * @param credentials      A [MarmosetCredentials] containing the student's
     *                         Marmoset campus UID and password.
     * @param assignmentInfo   The parsed assignment info containing the course
     *                         name, project number, and semester.
     * @param submissionUrl    The URL of the Marmoset submission server,
     *                         sourced from the project configuration file.
     * @param activeConnection An atomic reference used to publish the active
     *                         [HttpURLConnection] so that the coroutine cancellation
     *                         handler can attempt to disconnect it.
     * @param isActive         A callback that returns true while the calling
     *                         coroutine's continuation remains active, and false
     *                         after cancellation.
     *
     * @throws UploadException       if the server returns a non-2xx response or a network failure occurs.
     * @throws CancellationException if cancellation is detected while performing the upload.
     * @throws IOException           if the archive file cannot be opened.
     * @throws URISyntaxException    if [submissionUrl] is not a valid URI.
     * @throws MalformedURLException if the URI cannot be converted to a URL.
     */
    private fun uploadBlocking(
        zipFile: File,
        credentials: MarmosetCredentials,
        assignmentInfo: AssignmentInfo,
        submissionUrl: String,
        activeConnection: AtomicReference<HttpURLConnection?>,
        isActive: () -> Boolean
    ) {
        val connection = URI(submissionUrl).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        activeConnection.set(connection)

        try {
            if (!isActive()) {
                throw CancellationException(MarmosetSubmitterBundle.message("uploadService.error.uploadCanceled"))
            }

            connection.requestMethod = "POST"
            connection.doOutput = true

            connection.setRequestProperty(
                "Content-Type",
                "multipart/form-data; boundary=$BOUNDARY"
            )

            connection.outputStream.use { output ->

                // helper to write a plain text form field
                fun writeText(value: String) {
                    output.write(value.toByteArray(Charsets.UTF_8))
                }

                // helper to write a multipart form field
                fun writeField(name: String, value: String) {
                    writeText("--$BOUNDARY$CRLF")
                    writeText("Content-Disposition: form-data; name=\"$name\"$CRLF")
                    writeText(CRLF)
                    writeText(value)
                    writeText(CRLF)
                }

                // text fields - mimics the -F key=value curl arguments
                writeField("campusUID", credentials.username)
                writeField("password", credentials.password)
                writeField("semester", assignmentInfo.semester)
                writeField("courseName", assignmentInfo.courseName)
                writeField("projectNumber", assignmentInfo.projectNumber)

                // file field - mimics -F 'submittedFiles=@solution.zip'
                writeText("--$BOUNDARY$CRLF")
                writeText(
                    "Content-Disposition: form-data; " +
                            "name=\"submittedFiles\"; " +
                            "filename=\"${zipFile.name}\"$CRLF")
                writeText("Content-Type: application/zip$CRLF")
                writeText(CRLF)

                // write the zip file bytes to the output stream, checking for
                // cancellation between each 8KB chunk
                zipFile.inputStream().use { fileInput ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Int

                    do {
                        if (!isActive()) {
                            throw CancellationException(MarmosetSubmitterBundle.message("uploadService.error.uploadCanceled"))
                        }
                        bytesRead = fileInput.read(buffer)
                        if (bytesRead > 0) {
                            output.write(buffer, 0, bytesRead)
                        }
                    } while (bytesRead != -1)
                }

                // final boundary
                writeText(CRLF)
                writeText("--$BOUNDARY--$CRLF")
                output.flush()
            }

            if (!isActive()) {
                throw CancellationException(MarmosetSubmitterBundle.message("uploadService.error.uploadCanceled"))
            }

            // check HTTP response code
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                val message = connection.errorStream
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    ?: MarmosetSubmitterBundle.message("uploadService.error.noMessage")
                val errorMessage = when (responseCode) {
                    403 -> MarmosetSubmitterBundle.message(
                        "uploadService.error.http403",
                        credentials.username
                    )
                    404 -> MarmosetSubmitterBundle.message(
                        "uploadService.error.http404",
                        assignmentInfo.semester,
                        assignmentInfo.courseName,
                        assignmentInfo.projectNumber
                    )
                    else -> MarmosetSubmitterBundle.message(
                        "uploadService.error.uploadFailed",
                        responseCode,
                        message
                    )
                }
                throw UploadException(responseCode, errorMessage)
            }
        } catch (e: UnknownHostException) {
            throw UploadException(
                message = MarmosetSubmitterBundle.message("uploadService.error.unknownHost", e.message ?: ""),
                cause = e
            )
        } catch (e: ConnectException) {
            throw UploadException(
                message = MarmosetSubmitterBundle.message("uploadService.error.connect", e.message ?: ""),
                cause = e
            )
        } catch (e: SocketTimeoutException) {
            throw UploadException(
                message = MarmosetSubmitterBundle.message("uploadService.error.timeout"),
                cause = e
            )
        } catch (e: IOException) {
            if (e is FileNotFoundException) {
                throw e
            }
            throw UploadException(
                message = MarmosetSubmitterBundle.message(
                    "uploadService.error.network",
                    e.message ?: MarmosetSubmitterBundle.message("uploadService.error.unknown")
                ),
                cause = e
            )
        } finally {
            activeConnection.compareAndSet(connection, null)
            connection.disconnect()
        }
    }
}

/**
 * Exception thrown by [UploadService] when an upload or network operation fails.
 * Carries an HTTP response code when the server returned a non-2xx response.
 *
 * @param responseCode The HTTP response code returned by the server, or null for a network failure.
 * @param message      A descriptive message describing the failure.
 * @param cause        The underlying network failure, if any.
 */
class UploadException(
    val responseCode: Int? = null,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)
