package edu.ycp.cs.marmosetsubmitter.actions

import com.intellij.openapi.project.Project
import com.intellij.platform.util.progress.reportProgressScope
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import edu.ycp.cs.marmosetsubmitter.services.AssignmentInfo
import edu.ycp.cs.marmosetsubmitter.services.MarmosetCredentials
import edu.ycp.cs.marmosetsubmitter.services.PluginConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.File

class SubmissionWorkflowTest : BasePlatformTestCase() {

    fun testRunsSubmissionStagesInOrderAndReturnsSuccess() {
        val calls = mutableListOf<String>()

        val result = execute(workflow(calls))

        assertEquals(SubmissionResult.UploadSucceeded(assignmentInfo.projectNumber), result)
        assertEquals(listOf("config", "assignmentInfo", "zip", "credentials", "upload"), calls)
    }

    fun testLoginCancellationSkipsUpload() {
        val calls = mutableListOf<String>()

        val result = execute(workflow(calls, credentials = null))

        assertSame(SubmissionResult.LoginCanceled, result)
        assertEquals(listOf("config", "assignmentInfo", "zip", "credentials"), calls)
    }

    fun testUploadFailureIsReturnedWithoutChangingTheError() {
        val calls = mutableListOf<String>()
        val failure = IllegalStateException("upload rejected")

        val result = execute(
            workflow(calls, uploadResult = SubmissionResult.UploadFailed(failure))
        )

        assertEquals(listOf("config", "assignmentInfo", "zip", "credentials", "upload"), calls)
        assertSame(failure, (result as SubmissionResult.UploadFailed).error)
    }

    fun testFailureStopsLaterStagesAndPropagates() {
        val calls = mutableListOf<String>()
        val failure = IllegalStateException("assignment info invalid")
        val workflow = workflow(calls, assignmentInfoLoader = { _, _ ->
            calls += "assignmentInfo"
            throw failure
        })

        val thrown = runCatching { execute(workflow) }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertEquals(failure.message, thrown?.message)
        assertEquals(listOf("config", "assignmentInfo"), calls)
    }

    fun testCancellationPropagatesAndSkipsLaterStages() {
        val calls = mutableListOf<String>()
        val cancellation = CancellationException("submission canceled")
        val workflow = workflow(calls, assignmentInfoLoader = { _, _ ->
            calls += "assignmentInfo"
            throw cancellation
        })

        val thrown = runCatching { execute(workflow) }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(cancellation.message, thrown?.message)
        assertEquals(listOf("config", "assignmentInfo"), calls)
    }

    fun testSubmissionFailureMessageUsesExceptionDetail() {
        val message = submissionFailureMessage(IllegalStateException("network unavailable"))

        assertTrue(message.contains("Submission failed"))
        assertTrue(message.contains("network unavailable"))
    }

    fun testSubmissionFailureMessageUsesFallbackWhenExceptionHasNoMessage() {
        val message = submissionFailureMessage(IllegalStateException())

        assertTrue(message.contains("Submission failed"))
        assertTrue(message.contains("Unknown error"))
    }

    private fun execute(workflow: SubmissionWorkflow): SubmissionResult = runBlocking {
        reportProgressScope(size = 5) { progress ->
            workflow.perform(project, progress)
        }
    }

    private fun workflow(
        calls: MutableList<String>,
        credentials: MarmosetCredentials? = MarmosetCredentials("student", "secret"),
        uploadResult: SubmissionResult = SubmissionResult.UploadSucceeded(assignmentInfo.projectNumber),
        assignmentInfoLoader: suspend (Project, PluginConfig) -> AssignmentInfo = { _, _ ->
            calls += "assignmentInfo"
            assignmentInfo
        }
    ) = SubmissionWorkflow(
        loadConfig = {
            calls += "config"
            config
        },
        loadAssignmentInfo = assignmentInfoLoader,
        createZip = { _, _ ->
            calls += "zip"
            File("submission.zip")
        },
        getCredentials = {
            calls += "credentials"
            credentials
        },
        uploadSubmission = { _, _, _, _ ->
            calls += "upload"
            uploadResult
        }
    )

    private companion object {
        val config = PluginConfig(
            submissionUrl = "https://marmoset.example/submit",
            assignmentInfoFilename = "assignment_info.cmake",
            useRunConfigurationBasedSubmissions = false,
            useAssignmentInfoYear = false,
            allowedFilenames = null,
            allowedExtensions = null,
            excludedFilenames = emptySet(),
            excludedDirectories = emptySet(),
            excludedExtensions = emptySet(),
            zipFilenameSuffix = "_submission"
        )
        val assignmentInfo = AssignmentInfo(
            courseName = "CS 350",
            term = "Fall",
            projectNumber = "assign01",
            semester = "Fall 2026",
            submissionDir = File("submission")
        )
    }
}