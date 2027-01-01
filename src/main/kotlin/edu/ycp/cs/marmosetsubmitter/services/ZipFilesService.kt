
package edu.ycp.cs.marmosetsubmitter.services

import com.intellij.platform.util.progress.reportProgressScope
import edu.ycp.cs.marmosetsubmitter.MarmosetSubmitterBundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Service that creates a zip file containing the student's project files
 * for submission to the Marmoset server.
 *
 * Files are included or excluded based on the following rules, all of
 * which are sourced from the plugin configuration file:
 *   - Only files with names in the allowedFilenames list are included
 *     (if null, all filenames are allowed ... more restrictive than allowedExtensions)
 *   - Only files with extensions in the allowedExtensions list are included
 *     (if null, all extensions are allowed)
 *   - Files with names in the excludedFilenames list are excluded
 *   - Files with extensions in the excludedExtensions list are excluded
 *   - Directories with names in the excludedDirectories list are not recursed
 *     and their contents are excluded entirely
 *   - Symbolic links are never included or followed
 *   - Wildcard patterns using '*' are supported for excluded filenames
 *     and excluded directories.
 */
class ZipFilesService() {

    /**
     * Creates a zip file containing the project files that satisfy the
     * specified inclusion and exclusion rules. Symbolic links are excluded
     * so files outside the selected submission directory are never followed.
     *
     * This function reports each file as a coroutine progress step, performs
     * blocking file operations, and cooperates with coroutine cancellation. Call
     * it from Dispatchers.IO. If the user cancels the operation or an exception
     * occurs during zipping, any partially created zip file is deleted before
     * the exception is propagated to the caller.
     *
     * @param zipFilename         The name of the zip file to create inside
     *                            [submissionDir]. Any existing file with the same
     *                            name will be overwritten.
     * @param allowedFilenames    A whitelist of exact filenames to include in the
     *                            zip file. A value of null indicates that all
     *                            filenames are allowed. When set, only files whose
     *                            names appear in this set will be included,
     *                            regardless of extension. This is a more restrictive
     *                            filter than [allowedExtensions].
     * @param allowedExtensions   A whitelist of file extensions to include in the
     *                            zip file. A value of null indicates that all
     *                            extensions are allowed. An empty set indicates
     *                            that no files will be included.
     * @param excludedExtensions  A set of file extensions to exclude from the zip file.
     * @param excludedFilenames   A set of exact filenames or wildcard patterns to
     *                            exclude from the zip file. Use '*' as a wildcard
     *                            to match any sequence of characters (e.g.
     *                            "*_output.txt" excludes all files ending with
     *                            "_output.txt").
     * @param excludedDirectories A set of exact directory names or wildcard patterns
     *                            to exclude from the zip file. Use '*' as a wildcard
     *                            to match any sequence of characters (e.g.
     *                            "cmake-build-*" excludes all directories starting
     *                            with "cmake-build-"). Neither the matching directory
     *                            nor any of its contents will be included.
     * @param submissionDir       The directory containing the files to zip and
     *                            submit. In Mode 1 this is always the project
     *                            root directory. In Mode 2 this is the directory
     *                            containing the assignment info file, which may
     *                            be a subdirectory of the project root or the
     *                            project root itself, depending on how the
     *                            assignment mapping file is structured. The zip
     *                            file is created inside this directory.
     * @return A [File] reference to the created zip file.
     * @throws IllegalStateException if the current coroutine context has no [Job],
     *         the zip filename is not a single filename, or an existing zip
     *         file cannot be deleted.
     * @throws CancellationException if the coroutine is canceled while scanning
     *         or zipping files. Any partially created zip file is deleted.
     * @throws IOException if a source file cannot be read or the zip file cannot
     *         be written. Any partially created zip file is deleted.
     */
    suspend fun zipProject(
        zipFilename: String,
        allowedFilenames: Set<String>? = null,   // null = no restriction
        allowedExtensions: Set<String>? = null,  // null = allow all
        excludedExtensions: Set<String>,
        excludedFilenames: Set<String>,
        excludedDirectories: Set<String>,
        submissionDir: File                      // in mode 1 (direct submission) = project root;
                                                  // in mode 2 (run config based submission) = directory specified in mapping file
    ): File {
        val baseDirPath = submissionDir.toPath().toRealPath()
        val canonicalSubmissionDir = baseDirPath.toFile()
        val zipPath = try {
            Paths.get(zipFilename)
        } catch (_: InvalidPathException) {
            error(MarmosetSubmitterBundle.message("zipFilesService.error.invalidZipFilename"))
        }
        if (zipPath.isAbsolute || zipPath.nameCount != 1 || zipPath.fileName?.toString() != zipFilename ||
            zipFilename == "." || zipFilename == ".."
        ) {
            error(MarmosetSubmitterBundle.message("zipFilesService.error.invalidZipFilename"))
        }
        val zipFile = File(canonicalSubmissionDir, zipFilename)
        val job = currentCoroutineContext()[Job]?: error(MarmosetSubmitterBundle.message("zipFilesService.error.noJob"))
        var zippedSuccessfully = false

        try {
            job.ensureActive()

            // remove an existing zip archive, if one exists
            if (Files.exists(zipFile.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.deleteIfExists(zipFile.toPath())
            ) {
                error(MarmosetSubmitterBundle.message("zipFilesService.error.cannotDeleteExistingZipFile", zipFile.absolutePath))
            }

            // create list of files to zip
            val filesToZip = canonicalSubmissionDir.walkTopDown()
                .onEnter { dir ->
                    job.ensureActive()
                    !Files.isSymbolicLink(dir.toPath()) && !matchesAnyPattern(dir.name, excludedDirectories)
                }
                .filter {
                    job.ensureActive()
                    !Files.isSymbolicLink(it.toPath()) && it.isFile
                }
                .filter {
                    job.ensureActive()
                    !matchesAnyPattern(it.name, excludedFilenames)
                }
                .filter {
                    job.ensureActive()
                    !excludedExtensions.contains(it.extension.lowercase())
                }
                .filter {
                    job.ensureActive()
                    (allowedExtensions == null) || allowedExtensions.contains(it.extension.lowercase())
                }
                .filter {
                    job.ensureActive()
                    (allowedFilenames == null) || allowedFilenames.contains(it.name)
                }
                .toList()

            job.ensureActive()

            if (filesToZip.isEmpty()) {
                ZipOutputStream(FileOutputStream(zipFile)).use { }
            } else {
                reportProgressScope(size = filesToZip.size) { progress ->
                    ZipOutputStream(FileOutputStream(zipFile)).use { zipOut ->
                        filesToZip.forEach { file ->
                            progress.itemStep(
                                MarmosetSubmitterBundle.message(
                                    "zipFilesService.zippingFile",
                                    file.relativeTo(canonicalSubmissionDir)
                                )
                            ) {
                                job.ensureActive()
                                addFileToZip(job, file, baseDirPath, zipOut)
                            }
                        }
                    }
                }
            }

            job.ensureActive()
            zippedSuccessfully = true
            return zipFile
        } finally {
            // delete a partial zip archive if cancellation or an exception prevented successful completion.
            if (!zippedSuccessfully && Files.exists(zipFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(zipFile.toPath())
            }
        }
    }

    /**
     * Returns true if the given name matches any of the patterns in the set.
     * Patterns may contain '*' as a wildcard that matches any sequence of
     * characters. Exact matches (no wildcard) are also supported.
     *
     * Examples:
     *   matchesWildcard("test1_output.txt", setOf("*_output.txt")) returns true
     *   matchesWildcard(".DS_Store",        setOf(".DS_Store"))    returns true
     *   matchesWildcard("main.cpp",         setOf("*_output.txt")) returns false
     *
     * @param name     The filename or directory name to test.
     * @param patterns The set of exact names or wildcard patterns to match against.
     * @return True if the name matches any pattern in the set.
     */
    private fun matchesAnyPattern(name: String, patterns: Set<String>): Boolean {
        return patterns.any { pattern ->
            if (pattern.contains('*')) {
                // Split on '*' and escape each part, then rejoin with '.*'
                val regex = Regex(
                    "^" + pattern.split("*").joinToString(".*") { Regex.escape(it) } + "$"
                )
                regex.matches(name)
            } else {
                name == pattern
            }
        }
    }

    /**
     * Adds a single file to the zip archive as a [ZipEntry]. The entry path
     * is the file's path relative to the project base directory, with
     * backslashes replaced by forward slashes for cross-platform compatibility.
     * File bytes are written using [copyStream] which supports cancellation during
     * writing.
     *
     * @param job         The current [Job]
     * @param file        The file to add to the zip archive.
     * @param baseDirPath The project base directory path, used to compute
     *                    the relative entry path within the zip file.
     * @param zipOut      The [ZipOutputStream] to write the file entry to.
     * @throws CancellationException if the user cancels the operation
     *                               between chunks.
     */
    private fun addFileToZip(job: Job, file: File, baseDirPath: Path, zipOut: ZipOutputStream) {
        job.ensureActive()

        val relativeZipPath = baseDirPath
            .relativize(file.toPath())
            .toString()
            .replace("\\", "/")

        zipOut.putNextEntry(ZipEntry(relativeZipPath))
        file.inputStream().use { input -> copyStream(job, input, zipOut) }
        zipOut.closeEntry()
    }

    /**
     * Copies bytes from the input stream to the zip output stream in 8KB
     * chunks. Checks to see if current job is still active between each chunk
     * to support cancellation of large file writes.
     *
     * @param job    The current [Job]
     * @param input  The input stream to read file bytes from.
     * @param zipOut The [ZipOutputStream] to write the bytes to.
     * @throws CancellationException if the user cancels the operation
     *                               between chunks.
     */
    private fun copyStream(job: Job, input: InputStream, zipOut: ZipOutputStream) {
        val buffer = ByteArray(8192)
        var bytesRead: Int
        while (input.read(buffer).also { bytesRead = it } != -1) {
            job.ensureActive()
            zipOut.write(buffer, 0, bytesRead)
        }
    }
}
