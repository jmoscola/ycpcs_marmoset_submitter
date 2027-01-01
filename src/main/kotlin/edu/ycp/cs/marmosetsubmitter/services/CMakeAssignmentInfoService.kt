package edu.ycp.cs.marmosetsubmitter.services

import edu.ycp.cs.marmosetsubmitter.MarmosetSubmitterBundle
import com.intellij.openapi.project.Project
import java.io.File
import java.nio.file.Files

/**
 * Data class representing the assignment information parsed from a CMake
 * assignment info file. The semester field is derived automatically from
 * the term and the current year and does not need to be present in the
 * CMake file.
 *
 * @property courseName    The name of the course (e.g. "CS 350").
 * @property term          The academic term (e.g. "Fall").
 * @property projectNumber The assignment identifier (the name field in Marmoset) (e.g. "assign01").
 * @property semester      The full semester string derived from the term and
 *                         either the current system year (via [java.time.Year.now])
 *                         or the YEAR field in the CMake assignment info file,
 *                         depending on the value of useAssignmentInfoYear
 *                         in the plugin configuration file (e.g. "Fall 2026").
 * @property submissionDir The directory containing the files to be zipped
 *                         and submitted. In Mode 1 (single project), this is
 *                         always the project root directory. In Mode 2 (run
 *                         configuration based), this is the directory
 *                         containing the assignment info file which may be
 *                         a subdirectory of the project root (e.g.
 *                         "CS370_Assign01_Fa25") or the project root itself
 *                         if all assignment info files are stored at the
 *                         top level.
 */
data class AssignmentInfo(
    val courseName: String,
    val term: String,
    val projectNumber: String,
    val semester: String,
    val submissionDir: File
)

/**
 * Service that locates and parses a CMake assignment info file. The
 * assignment info file uses CMake [set()] syntax to define the course
 * name, term, and project number required for submission to the
 * Marmoset server.
 *
 * The expected format of the assignment info file is as follows:
 * ```
 * set(COURSE_NAME "CS 350")
 * set(TERM "Fall")
 * set(YEAR "2026")  // optional: only required when useAssignmentInfoYear=true
 * set(PROJECT_NUMBER "assign01")
 * ```
 *
 * In Mode 1 (single project), the assignment info file is located in
 * the project root directory. In Mode 2 (run configuration based), the
 * assignment info file may be located in a subdirectory of the project
 * root or in the project root itself, as specified by the mapping file.
 *
 * @param project The current project, used to resolve the project
 *                root directory.
 * @see AssignmentInfo
 */
class CMakeAssignmentInfoService(private val project: Project) {

    /**
     * Contains the regular expression used to parse CMake [set()] commands
     * from the assignment info file. The pattern matches both quoted and
     * unquoted values:
     * ```
     * set(COURSE_NAME "CS 350")   // quoted
     * set(PROJECT_NUMBER assign01) // unquoted
     * ```
     * Capture group 1 contains the key (e.g. "COURSE_NAME").
     * Capture group 2 contains the value (e.g. "CS 350").
     */
    companion object {
        // Matches:  set(KEY "value")  or  set(KEY value)
        private val SET_REGEX = Regex("""^\s*set\(\s*(\w+)\s+"?([^")]+)"?\s*\)""")
    }

    /**
     * Locates and parses the specified CMake assignment info file. The file
     * path is resolved relative to the project root directory and may point
     * to a file in the project root or in any subdirectory. Extracts the
     * COURSE_NAME, TERM, and PROJECT_NUMBER fields and returns them as an
     * [AssignmentInfo] instance. The semester field is derived from the
     * parsed term and either the current system year or the YEAR field in
     * the file, depending on the value of [useAssignmentInfoYear].
     *
     * Both quoted and unquoted CMake values are supported:
     * ```
     * set(COURSE_NAME "CS 350")    // quoted
     * set(PROJECT_NUMBER assign01) // unquoted
     * ```
     *
     * @param filename             The path to the CMake assignment info file
     *                             to parse, relative to the project root
     *                             directory. May include subdirectory path
     *                             components (e.g.
     *                             "CS370_Assign01_Fa25/assignment_info.cmake")
     *                             or may be a filename in the project root
     *                             (e.g. "assignment_info.cmake").
     * @param useAssignmentInfoYear If true, the YEAR field is read from the
     *                             assignment info file and used to construct
     *                             the semester string. If false, the current
     *                             system year is determined automatically via
     *                             [java.time.Year.now]. Defaults to false.
     * @param submissionDir        The directory containing the files to be
     *                             zipped and submitted. In Mode 1 this is the
     *                             project root. In Mode 2 this is the directory
     *                             containing the assignment info file, which
     *                             may be a subdirectory or the project root.
     * @return An [AssignmentInfo] containing the parsed course name, term,
     *         project number, derived semester, and submission directory.
     * @throws IllegalStateException if the project base path cannot be
     *         determined, if the file or submission directory is outside the
     *         project or does not exist, if any required field is absent from
     *         the file, or if [useAssignmentInfoYear] is true and the YEAR
     *         field is absent from the file. Note that Kotlin's [error]
     *         function is used to throw this exception.
     */
    fun parse(
        filename: String,
        useAssignmentInfoYear: Boolean = false,
        submissionDir: File
    ): AssignmentInfo {
        val basePath = project.basePath
            ?: error(
                MarmosetSubmitterBundle.message("cmakeAssignmentInfoService.error.projectPathNotFound")
            )

        val pathResolver = ProjectPathResolver(basePath)
        val cmakeFilePath = pathResolver.resolveProjectRelativePath(filename)
        val safeFilename = escapeHtml(filename)

        if (!Files.isRegularFile(cmakeFilePath)) {
            error(
                MarmosetSubmitterBundle.message("cmakeAssignmentInfoService.error.assignmentInfoFileNotFound", safeFilename)
            )
        }

        val validatedSubmissionDir = pathResolver.resolveDirectoryInsideProject(submissionDir.toPath())
        val properties = mutableMapOf<String, String>()

        cmakeFilePath.toFile().forEachLine { line ->
            val match = SET_REGEX.find(line) ?: return@forEachLine
            val (key, value) = match.destructured
            properties[key] = value.trim()
        }

        val year = if (useAssignmentInfoYear) {
            properties["YEAR"]
                ?: error(MarmosetSubmitterBundle.message("cmakeAssignmentInfoService.error.missingYear", safeFilename))
        } else {
            java.time.Year.now().toString()
        }

        return AssignmentInfo(
            courseName    = properties["COURSE_NAME"]    ?: error(MarmosetSubmitterBundle.message("cmakeAssignmentInfoService.error.missingCourseName", safeFilename)),
            term          = properties["TERM"]           ?: error(MarmosetSubmitterBundle.message("cmakeAssignmentInfoService.error.missingTerm", safeFilename)),
            projectNumber = properties["PROJECT_NUMBER"] ?: error(MarmosetSubmitterBundle.message("cmakeAssignmentInfoService.error.missingProjectNumber", safeFilename)),
            semester      = "${properties["TERM"]} $year",
            submissionDir = validatedSubmissionDir.toFile()
        )
    }

    private fun escapeHtml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
