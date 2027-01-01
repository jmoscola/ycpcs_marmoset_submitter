package edu.ycp.cs.marmosetsubmitter.services

import edu.ycp.cs.marmosetsubmitter.MarmosetSubmitterBundle
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Resolves paths relative to a project and prevents them from escaping its canonical root.
 *
 * Existing path components are canonicalized, so a symbolic link that points outside the
 * project is rejected even when a later component of the requested path does not exist.
 *
 * @param projectBasePath The filesystem path used as the project root. It must exist and be
 *        accessible so its canonical real path can be resolved.
 *
 * @throws IOException if the project path does not exist or cannot be resolved to its real path.
 * @throws InvalidPathException if [projectBasePath] is not a valid filesystem path.
 */
internal class ProjectPathResolver(projectBasePath: String) {

    /** The canonical real path used as the boundary for project-relative resolution. */
    val projectRoot: Path = Paths.get(projectBasePath).toRealPath()

    /**
     * Resolves a configured or mapped path relative to [projectRoot]. Absolute paths and paths
     * that normalize outside the project are rejected. Existing path components are resolved to
     * their real locations, which also rejects symbolic links that escape the project. The final
     * path does not need to exist; if it does not, the existing ancestors are still checked and
     * the returned path is formed from their canonical location.
     *
     * @param relativePath The path to resolve, expressed relative to the project root.
     *
     * @return The absolute, normalized path under [projectRoot], canonicalized when the requested path
     *         already exists.
     * @throws IllegalStateException if [relativePath] is invalid, absolute, escapes the project
     *         after normalization, or resolves through a symbolic link outside the project.
     */
    fun resolveProjectRelativePath(relativePath: String): Path {
        val requestedPath = try {
            Paths.get(relativePath)
        } catch (_: InvalidPathException) {
            invalidPath(relativePath)
        }

        if (requestedPath.isAbsolute) {
            invalidPath(relativePath)
        }

        val resolvedPath = projectRoot.resolve(requestedPath).normalize()
        if (!resolvedPath.startsWith(projectRoot)) {
            invalidPath(relativePath)
        }

        return resolveExistingAncestors(resolvedPath, relativePath)
    }

    /**
     * Resolves [directory] to its real filesystem location and verifies that it is a directory
     * inside [projectRoot]. Unlike [resolveProjectRelativePath], this method accepts a [Path]
     * rather than resolving a project-relative string; the supplied path is interpreted by the
     * filesystem as-is.
     *
     * @param directory The directory to canonicalize and validate.
     *
     * @return The directory's canonical path, located inside [projectRoot].
     *
     * @throws IllegalStateException if the directory does not exist, cannot be resolved, is not
     *         a directory, or resolves outside the project.
     */
    fun resolveDirectoryInsideProject(directory: Path): Path {
        val realDirectory = try {
            directory.toRealPath()
        } catch (_: IOException) {
            invalidPath(directory.toString())
        }

        if (!realDirectory.startsWith(projectRoot) || !Files.isDirectory(realDirectory)) {
            invalidPath(directory.toString())
        }

        return realDirectory
    }

    /**
     * Canonicalizes the deepest existing ancestor of [path] and safely appends any missing
     * components. The ancestor search does not follow a symbolic link while checking whether a
     * component exists; [Path.toRealPath] then resolves it, allowing this method to detect links
     * whose targets leave [projectRoot]. The final path is canonicalized as well if it exists.
     *
     * @param path The normalized candidate path under [projectRoot].
     * @param originalPath The user-provided path, retained for the validation error message.
     *
     * @return The canonical path if it exists, or the normalized path under the canonical
     *         ancestor if one or more trailing components are missing.
     *
     * @throws IllegalStateException if an ancestor or the existing candidate cannot be resolved,
     *         or if canonicalization places any part of the path outside [projectRoot].
     */
    private fun resolveExistingAncestors(path: Path, originalPath: String): Path {
        var existingAncestor = path
        while (!Files.exists(existingAncestor, LinkOption.NOFOLLOW_LINKS)) {
            if (existingAncestor == projectRoot) {
                return path
            }
            existingAncestor = existingAncestor.parent ?: invalidPath(originalPath)
        }

        val realAncestor = try {
            existingAncestor.toRealPath()
        } catch (_: IOException) {
            invalidPath(originalPath)
        }

        if (!realAncestor.startsWith(projectRoot)) {
            invalidPath(originalPath)
        }

        if (existingAncestor == path) {
            return realAncestor
        }

        val resolvedPath = realAncestor
            .resolve(existingAncestor.relativize(path))
            .normalize()
        if (!resolvedPath.startsWith(projectRoot)) {
            invalidPath(originalPath)
        }

        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            val realPath = try {
                path.toRealPath()
            } catch (_: IOException) {
                invalidPath(originalPath)
            }
            if (!realPath.startsWith(projectRoot)) {
                invalidPath(originalPath)
            }
            return realPath
        }

        return resolvedPath
    }

    /**
     * Throws the localized invalid-path error after escaping characters that could be interpreted
     * as HTML markup in the message bundle's HTML-formatted error text.
     *
     * @param path The path to include safely in the error message.
     *
     * @throws IllegalStateException always, with the localized invalid-path message.
     */
    private fun invalidPath(path: String): Nothing {
        val safePath = path
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        error(MarmosetSubmitterBundle.message("projectPathResolver.error.invalidPath", safePath))
    }
}