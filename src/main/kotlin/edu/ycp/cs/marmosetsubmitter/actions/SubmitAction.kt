package edu.ycp.cs.marmosetsubmitter.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.currentThreadCoroutineScope
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.withModalProgress
import com.intellij.platform.util.progress.RawProgressReporter
import com.intellij.platform.util.progress.reportRawProgress
import edu.ycp.cs.marmosetsubmitter.MarmosetSubmitterBundle
import edu.ycp.cs.marmosetsubmitter.dialog.LoginDialog
import edu.ycp.cs.marmosetsubmitter.services.AssignmentInfo
import edu.ycp.cs.marmosetsubmitter.services.AssignmentMappingService
import edu.ycp.cs.marmosetsubmitter.services.CMakeAssignmentInfoService
import edu.ycp.cs.marmosetsubmitter.services.LoginCredentialsService
import edu.ycp.cs.marmosetsubmitter.services.MarmosetCredentials
import edu.ycp.cs.marmosetsubmitter.services.NoRunConfigurationException
import edu.ycp.cs.marmosetsubmitter.services.PluginConfig
import edu.ycp.cs.marmosetsubmitter.services.RunConfigurationService
import edu.ycp.cs.marmosetsubmitter.services.SubmitterConfigService
import edu.ycp.cs.marmosetsubmitter.services.UploadException
import edu.ycp.cs.marmosetsubmitter.services.UploadService
import edu.ycp.cs.marmosetsubmitter.services.ZipFilesService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Action that handles the submission of a student's project to the YCPCS
 * Marmoset submission server. This action is accessible from the main toolbar
 * and the Tools menu.
 *
 * The submission process consists of the following steps, all of which run
 * inside a single cancelable modal progress dialog:
 *   1. [loadConfig]         - Load and validate the plugin configuration (marmoset_submitter.properties).
 *   2. [loadAssignmentInfo] - Parse the CMake assignment info file (or resolve it through the
 *                             assignment info mapping file) to retrieve course and assignment details.
 *   3. [createZip]          - Zip the project files according to the rules specified in the configuration.
 *   4. [getCredentials]     - Prompt the user for their Marmoset credentials via a login dialog.
 *   5. [uploadSubmission]   - Upload the zip file to the Marmoset server using the collected
 *                             credentials and assignment information.
 *
 * Each step is a private suspending method. A step reports failure by
 * throwing an exception, except that [getCredentials] returns null when the
 * user cancels the login dialog and [uploadSubmission] converts upload
 * failures into a [SubmissionResult]. The [submit] method catches all exceptions
 * and displays dialogs, so every error is reported to the user in exactly one place.
 *
 * @see SubmitterConfigService
 * @see AssignmentMappingService
 * @see CMakeAssignmentInfoService
 * @see LoginCredentialsService
 * @see ZipFilesService
 * @see UploadService
 */
class SubmitAction : AnAction() {

    /**
     * The result of a submission attempt that ran to completion without
     * throwing. Failures other than a failed upload are reported by exception.
     */
    private sealed interface SubmissionResult {
        /** The user canceled the login dialog. */
        data object LoginCanceled : SubmissionResult

        /** The upload succeeded. */
        data class UploadSucceeded(val projectNumber: String) : SubmissionResult

        /** The upload failed; carries the message prepared by [UploadService]. */
        data class UploadFailed(val error: Exception) : SubmissionResult
    }

    /**
     * Invoked when the user triggers the 'Submit to Marmoset' action from either
     * the main toolbar or the Tools menu. Launches the submission workflow in a
     * coroutine so the event dispatch thread is never blocked.
     *
     * @param e The action event providing context, including the current project.
     */
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return

        currentThreadCoroutineScope().launch {
            submit(project)
        }
    }

    /**
     * Runs the submission workflow in a cancelable modal progress dialog and
     * reports the result to the user.
     *
     * Exceptions are handled as follows:
     *   - [NoRunConfigurationException]: an error dialog asking the user to select a Run Configuration.
     *   - [ProcessCanceledException]: rethrown; the IntelliJ platform requires this.
     *   - [CancellationException]: the user canceled, so a notification is shown and the
     *     exception is rethrown so the coroutine ends as canceled. This clause must precede
     *     the [Exception] clause because [CancellationException] is an [IllegalStateException].
     *   - Any other [Exception]: a generic "submission failed" error dialog.
     *
     * @param project The current project.
     */
    private suspend fun submit(project: Project) {
        val submissionResult = try {
            withModalProgress(
                project,
                MarmosetSubmitterBundle.message("submitAction.submissionDialogTitle")
            ) {
                reportRawProgress { reporter ->
                    performSubmission(project, reporter)
                }
            }
        } catch (e: NoRunConfigurationException) {
            showError(project, MarmosetSubmitterBundle.message("submitAction.error.noRunConfigSelected"))
            return
        } catch (e: ProcessCanceledException) {
            throw e  // IntelliJ platform cancellation exceptions must be rethrown
        } catch (e: CancellationException) {
            showSubmissionCanceled(project)
            throw e
        } catch (e: Exception) {
            showError(
                project,
                MarmosetSubmitterBundle.message(
                    "submitAction.submissionFailed",
                    e.message ?: MarmosetSubmitterBundle.message("submitAction.error.unknown")
                )
            )
            return
        }

        // the modal progress dialog has closed, show the result
        when (submissionResult) {
            SubmissionResult.LoginCanceled ->
                showSubmissionCanceled(project)
            is SubmissionResult.UploadSucceeded ->
                showSubmissionSuccessful(project, submissionResult.projectNumber)
            is SubmissionResult.UploadFailed ->
                showUploadError(project, submissionResult.error)
        }
    }

    /**
     * Performs the submission steps in order, updating the progress dialog
     * between steps. Exceptions thrown by a step propagate back up to the
     * caller [submit].
     *
     * @param project  The current project.
     * @param reporter The progress reporter of the enclosing modal progress dialog.
     *
     * @return The [SubmissionResult] of the submission.
     */
    private suspend fun performSubmission(project: Project, reporter: RawProgressReporter): SubmissionResult {
        reporter.text(MarmosetSubmitterBundle.message("submitAction.loadingPluginConfig"))
        reporter.fraction(null)  // null selects an indeterminate progress bar
        val config = loadConfig(project)

        reporter.text(MarmosetSubmitterBundle.message("submitAction.loadingAssignmentInfo"))
        val assignmentInfo = loadAssignmentInfo(project, config)

        reporter.text(MarmosetSubmitterBundle.message("submitAction.creatingZipArchive"))
        val zipFile = createZip(config, assignmentInfo, reporter)

        // zipping leaves the bar at 100%; the remaining steps cannot report a fraction,
        // so switch back to indeterminate progress bar
        reporter.fraction(null)
        reporter.text(MarmosetSubmitterBundle.message("submitAction.gettingCredentials"))
        val credentials = getCredentials(project) ?: return SubmissionResult.LoginCanceled

        reporter.text(MarmosetSubmitterBundle.message("submitAction.uploading", assignmentInfo.projectNumber))
        return uploadSubmission(zipFile, credentials, assignmentInfo, config)
    }

    /**
     * Loads and parses the plugin configuration file (marmoset_submitter.properties)
     * from the project root directory using [SubmitterConfigService].
     *
     * @param project The current project.
     *
     * @return A [PluginConfig] containing the parsed configuration values.
     *
     * @throws IllegalStateException if the configuration file is missing or a required
     *         property is absent.
     */
    private suspend fun loadConfig(project: Project): PluginConfig =
        withContext(Dispatchers.IO) {
            SubmitterConfigService(project).load()
        }

    /**
     * Resolves the assignment info filename and submission directory for the
     * current submission. The resolution strategy depends on the value of
     * [PluginConfig.useRunConfigurationBasedSubmissions]:
     *
     * In Mode 1 ([PluginConfig.useRunConfigurationBasedSubmissions] = false):
     * Returns [PluginConfig.assignmentInfoFilename] directly as the assignment
     * info filename, with the project root as the submission directory. The
     * run configuration is ignored entirely.
     *
     * In Mode 2 ([PluginConfig.useRunConfigurationBasedSubmissions] = true):
     * Reads the currently selected run configuration name, looks it up in the
     * mapping file specified by [PluginConfig.assignmentInfoFilename], and
     * returns the resolved assignment info file path. The submission directory
     * is derived from the resolved path. If the path includes a subdirectory
     * component (e.g. "CS370_Assign01_Fa25/assignment_info.cmake"), the
     * submission directory is that subdirectory. If the path is a filename
     * with no subdirectory component (e.g. "assign01_info.cmake"), the
     * submission directory is the project root.
     *
     * @param project The current project.
     * @param config  The plugin configuration.
     *
     * @return A [Pair] of the resolved assignment info filename and the
     *         resolved submission [File] directory.
     * @throws NoRunConfigurationException if Mode 2 is active and no run configuration is selected.
     * @throws IllegalStateException if the project directory cannot be determined, the mapping
     *         file is missing, or the selected run configuration has no entry in the mapping file.
     */
    private suspend fun resolveAssignmentInfoFilename(
        project: Project,
        config: PluginConfig
    ): Pair<String, File> {
        val projectBasePath = readAction { project.basePath }
            ?: throw IllegalStateException("The project directory could not be determined.")
        val projectDir = File(projectBasePath)

        if (!config.useRunConfigurationBasedSubmissions) {
            // Mode 1 -- use assignmentInfoFilename directly; submit from the project root
            return Pair(config.assignmentInfoFilename, projectDir)
        }

        // Mode 2 -- resolve via the mapping file and the selected run configuration
        val runConfigName = readAction {
            RunConfigurationService(project).getSelectedRunConfigurationName()
        } ?: throw NoRunConfigurationException()

        val assignmentInfoFilename = withContext(Dispatchers.IO) {
            AssignmentMappingService(project).resolve(config.assignmentInfoFilename, runConfigName)
        }

        // Derive the submission directory from the resolved path.
        // If the path includes a subdirectory component, use that subdirectory.
        // If the path has no subdirectory component (no '/'),
        // fall back to the project root directory.
        val subDirectory = assignmentInfoFilename
            .substringBeforeLast("/", missingDelimiterValue = "")
            .ifEmpty { "." }
        return Pair(assignmentInfoFilename, File(projectDir, subDirectory))
    }

    /**
     * Resolves and parses the assignment info file for the current submission.
     * Delegates to [resolveAssignmentInfoFilename] to determine the file and
     * submission directory for the current mode, then to
     * [CMakeAssignmentInfoService] to parse the file.
     *
     * @param project The current project.
     * @param config  The plugin configuration containing the assignment info
     *                filename (or mapping filename when in Mode 2), the
     *                [PluginConfig.useRunConfigurationBasedSubmissions] flag,
     *                and the [PluginConfig.useAssignmentInfoYear] flag.
     *
     * @return An [AssignmentInfo] containing the parsed course name, term, project
     *         number, semester, and submission directory.
     * @throws NoRunConfigurationException if Mode 2 is active and no run configuration is selected.
     * @throws IllegalStateException if the file cannot be resolved or a required field is absent.
     */
    private suspend fun loadAssignmentInfo(
        project: Project,
        config: PluginConfig
    ): AssignmentInfo {
        val (assignmentInfoFilename, submissionDir) = resolveAssignmentInfoFilename(project, config)

        return withContext(Dispatchers.IO) {
            CMakeAssignmentInfoService(project).parse(
                filename              = assignmentInfoFilename,
                useAssignmentInfoYear = config.useAssignmentInfoYear,
                submissionDir         = submissionDir
            )
        }
    }

    /**
     * Zips the project files into a single zip file for submission using
     * [ZipFilesService]. The zip filename is constructed from the project
     * number and the zip filename suffix specified in the plugin configuration.
     * Allowed filenames, allowed extensions, excluded filenames, excluded
     * directories, and excluded extensions are all sourced from the plugin
     * configuration.
     *
     * @param config         The plugin configuration containing zip options and exclusion rules.
     * @param assignmentInfo The parsed assignment info used to construct the zip filename.
     * @param reporter       The progress reporter that receives zipping progress.
     *
     * @return A [File] reference to the created zip file.
     *
     * @throws CancellationException if the user cancels while zipping; any partial zip is deleted.
     * @throws IOException if an I/O error occurs while creating the zip file.
     */
    private suspend fun createZip(
        config: PluginConfig,
        assignmentInfo: AssignmentInfo,
        reporter: RawProgressReporter
    ): File =
        withContext(Dispatchers.IO) {
            ZipFilesService().zipProject(
                zipFilename         = "${assignmentInfo.projectNumber}${config.zipFilenameSuffix}.zip",
                allowedFilenames    = config.allowedFilenames,
                allowedExtensions   = config.allowedExtensions,
                excludedExtensions  = config.excludedExtensions,
                excludedFilenames   = config.excludedFilenames,
                excludedDirectories = config.excludedDirectories,
                submissionDir       = assignmentInfo.submissionDir,
                inProgressText      = { text -> reporter.text(text) },
                inProgressFraction  = { fraction -> reporter.fraction(fraction) }
            )
        }

    /**
     * Displays the login dialog to collect the user's Marmoset credentials,
     * saves them securely using [LoginCredentialsService], and returns them
     * as a [MarmosetCredentials] instance. Previously saved credentials are
     * pre-populated in the login dialog via [LoginCredentialsService].
     *
     * @param project The current project.
     *
     * @return A [MarmosetCredentials] containing the username and password if
     *         the user confirmed the dialog, or null if the user canceled.
     */
    private suspend fun getCredentials(project: Project): MarmosetCredentials? =
        withContext(Dispatchers.EDT) {
            val loginService = LoginCredentialsService()
            val dialog = LoginDialog(project, loginService.getUsername(), loginService.getPassword())
            if (!dialog.showAndGet()) {
                return@withContext null
            }
            val credentials = MarmosetCredentials(dialog.username, dialog.password)
            // save username and password securely in persistent settings
            loginService.save(credentials)
            credentials
        }

    /**
     * Uploads the submission zip file to the Marmoset server using the provided
     * credentials and assignment information.
     *
     * Failures that originate from the upload itself are converted into
     * [SubmissionResult.UploadFailed]. [UploadService] prepares the user-facing
     * message for HTTP and network failures. Coroutine cancellation is deliberately
     * not caught and propagates to the caller.
     *
     * @param zipFile        The zip file to upload.
     * @param credentials    A [MarmosetCredentials] containing the username and password.
     * @param assignmentInfo The parsed assignment info (course name, project number, semester).
     * @param config         The plugin configuration containing the submission URL.
     *
     * @return [SubmissionResult.UploadSucceeded] on success, or [SubmissionResult.UploadFailed].
     *
     * @throws CancellationException if the user cancels the upload.
     */
    private suspend fun uploadSubmission(
        zipFile: File,
        credentials: MarmosetCredentials,
        assignmentInfo: AssignmentInfo,
        config: PluginConfig
    ): SubmissionResult =
        try {
            UploadService().upload(
                zipFile        = zipFile,
                credentials    = credentials,
                assignmentInfo = assignmentInfo,
                submissionUrl  = config.submissionUrl
            )
            SubmissionResult.UploadSucceeded(assignmentInfo.projectNumber)
        } catch (e: UploadException) {
            SubmissionResult.UploadFailed(e)
        } catch (e: IOException) {
            SubmissionResult.UploadFailed(e)
        }

    /**
     * Displays a submission-successful notification.
     *
     * @param project       The current project.
     * @param projectNumber The project number that was submitted.
     */
    private suspend fun showSubmissionSuccessful(project: Project, projectNumber: String) {
        withContext(Dispatchers.EDT) {
            if (!project.isDisposed) {
                Messages.showInfoMessage(
                    project,
                    MarmosetSubmitterBundle.message("submitAction.submissionSuccessful", projectNumber),
                    MarmosetSubmitterBundle.message("submitAction.submissionDialogTitle")
                )
            }
        }
    }

    /**
     * Displays a submission-canceled notification when the user cancels
     * the submission process.
     *
     * @param project The current project.
     */
    private suspend fun showSubmissionCanceled(project: Project) {
        withContext(Dispatchers.EDT) {
            if (!project.isDisposed) {
                Messages.showInfoMessage(
                    project,
                    MarmosetSubmitterBundle.message("submitAction.submissionCanceled"),
                    MarmosetSubmitterBundle.message("submitAction.submissionDialogTitle")
                )
            }
        }
    }

    /**
     * Displays an error dialog with the given message.
     *
     * @param project The current project.
     * @param message The message to display.
     */
    private suspend fun showError(project: Project, message: String) {
        withContext(Dispatchers.EDT) {
            if (!project.isDisposed) {
                Messages.showErrorDialog(
                    project,
                    message,
                    MarmosetSubmitterBundle.message("submitAction.submissionErrorDialogTitle")
                )
            }
        }
    }

    /**
     * Displays the upload failure message prepared by [UploadService].
     *
     * @param project The current project.
     * @param error   The exception that caused the upload to fail.
     */
    private suspend fun showUploadError(project: Project, error: Exception) {
        val detail = error.message ?: MarmosetSubmitterBundle.message("submitAction.error.unknown")
        showError(project, MarmosetSubmitterBundle.message("submitAction.submissionFailed", detail))
    }
}
