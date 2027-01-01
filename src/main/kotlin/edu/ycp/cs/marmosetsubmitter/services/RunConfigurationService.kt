package edu.ycp.cs.marmosetsubmitter.services

import com.intellij.execution.RunManager
import com.intellij.openapi.project.Project

/**
 * Service that queries the currently selected run configuration
 * from the JetBrains IDE's [RunManager]. Used in run
 * configuration based submission mode to determine which
 * assignment's properties to load.
 *
 * @param project The current project.
 * @param selectedConfigurationNameProvider Supplies the selected run configuration
 *        name; by default, this queries the project's [RunManager].
 * @see RunManager
 */
class RunConfigurationService(
    project: Project,
    private val selectedConfigurationNameProvider: () -> String? = {
        RunManager.getInstance(project).selectedConfiguration?.name
    }
) {

    /**
     * Returns the name of the currently selected run configuration,
     * or null if no run configuration is selected. Unexpected lookup
     * failures are propagated to the caller.
     *
     * @return The name of the selected run configuration, or null if none is selected.
     */
    fun getSelectedRunConfigurationName(): String? = selectedConfigurationNameProvider()
}

/**
 * Exception thrown by [SubmitAction] if no run configuration is
 * selected.
 */
class NoRunConfigurationException : Exception()