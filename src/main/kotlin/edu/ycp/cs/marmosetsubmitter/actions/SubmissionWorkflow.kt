package edu.ycp.cs.marmosetsubmitter.actions

import com.intellij.openapi.project.Project
import com.intellij.platform.util.progress.ProgressReporter
import edu.ycp.cs.marmosetsubmitter.MarmosetSubmitterBundle
import edu.ycp.cs.marmosetsubmitter.services.AssignmentInfo
import edu.ycp.cs.marmosetsubmitter.services.MarmosetCredentials
import edu.ycp.cs.marmosetsubmitter.services.PluginConfig
import java.io.File

/**
 * The result of a submission attempt that ran to completion without throwing.
 * Failures other than a failed upload are reported by exception.
 */
internal sealed interface SubmissionResult {
    /** The user canceled the login dialog. */
    data object LoginCanceled : SubmissionResult

    /** The upload succeeded. */
    data class UploadSucceeded(val projectNumber: String) : SubmissionResult

    /** The upload failed; carries the message prepared by the upload service. */
    data class UploadFailed(val error: Exception) : SubmissionResult
}

/** Runs submission stages in order, allowing each stage to be tested independently of UI. */
internal class SubmissionWorkflow(
    private val loadConfig: suspend (Project) -> PluginConfig,
    private val loadAssignmentInfo: suspend (Project, PluginConfig) -> AssignmentInfo,
    private val createZip: suspend (PluginConfig, AssignmentInfo) -> File,
    private val getCredentials: suspend (Project) -> MarmosetCredentials?,
    private val uploadSubmission: suspend (File, MarmosetCredentials, AssignmentInfo, PluginConfig) -> SubmissionResult
) {
    suspend fun perform(project: Project, progress: ProgressReporter): SubmissionResult {
        val config = progress.itemStep(MarmosetSubmitterBundle.message("submitAction.loadingPluginConfig")) {
            loadConfig(project)
        }

        val assignmentInfo = progress.itemStep(MarmosetSubmitterBundle.message("submitAction.loadingAssignmentInfo")) {
            loadAssignmentInfo(project, config)
        }

        val zipFile = progress.itemStep(MarmosetSubmitterBundle.message("submitAction.creatingZipArchive")) {
            createZip(config, assignmentInfo)
        }

        val credentials = progress.itemStep(MarmosetSubmitterBundle.message("submitAction.gettingCredentials")) {
            getCredentials(project)
        } ?: return SubmissionResult.LoginCanceled

        return progress.itemStep(MarmosetSubmitterBundle.message("submitAction.uploading", assignmentInfo.projectNumber)) {
            uploadSubmission(zipFile, credentials, assignmentInfo, config)
        }
    }
}

internal fun submissionFailureMessage(error: Exception): String =
    MarmosetSubmitterBundle.message(
        "submitAction.submissionFailed",
        error.message ?: MarmosetSubmitterBundle.message("submitAction.error.unknown")
    )