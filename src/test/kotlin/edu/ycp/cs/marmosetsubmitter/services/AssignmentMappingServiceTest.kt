package edu.ycp.cs.marmosetsubmitter.services

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File
import java.nio.file.Files

class AssignmentMappingServiceTest : BasePlatformTestCase() {

    private lateinit var projectDir: File

    override fun setUp() {
        super.setUp()
        projectDir = File(project.basePath!!)
        projectDir.mkdirs()
    }

    override fun tearDown() {
        projectDir.walkTopDown()
            .filter { it != projectDir }
            .sortedDescending()
            .forEach { it.delete() }
        super.tearDown()
    }

    private fun writeMappingFile(filename: String, content: String) {
        val mappingFile = File(projectDir, filename)
        mappingFile.parentFile.mkdirs()
        mappingFile.writeText(content)

        val projectRoot = projectDir.toPath().toAbsolutePath().normalize()
        content.lineSequence().forEach { line ->
            val value = Regex("""^\s*set\(\s*\w+\s+"?([^")]+)"?\s*\)""")
                .find(line)?.groupValues?.get(1) ?: return@forEach
            val target = projectRoot.resolve(value).normalize()
            if (target.startsWith(projectRoot) && !Files.exists(target)) {
                Files.createDirectories(target.parent)
                Files.createFile(target)
            }
        }
    }

    // ── Successful resolution - subdirectory style ────────────────────────────

    fun testResolveSubdirectoryStyleMapping() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote      "CS370_Assign01_Fa25/assignment_info.cmake")
            set(RollinTrain_MS1 "CS370_Assign02_Fa25/assignment_info_ms1.cmake")
            set(RollinTrain_MS2 "CS370_Assign02_Fa25/assignment_info_ms2.cmake")
            set(LimeLight       "CS370_Assign03_Fa25/assignment_info.cmake")
        """.trimIndent())

        val result = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "DonQuixote"
        )

        assertEquals("CS370_Assign01_Fa25/assignment_info.cmake", result)
    }

    fun testResolveSubdirectoryStyleMappingSecondEntry() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote      "CS370_Assign01_Fa25/assignment_info.cmake")
            set(RollinTrain_MS1 "CS370_Assign02_Fa25/assignment_info_ms1.cmake")
            set(RollinTrain_MS2 "CS370_Assign02_Fa25/assignment_info_ms2.cmake")
            set(LimeLight       "CS370_Assign03_Fa25/assignment_info.cmake")
        """.trimIndent())

        val result = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "RollinTrain_MS1"
        )

        assertEquals("CS370_Assign02_Fa25/assignment_info_ms1.cmake", result)
    }

    // ── Successful resolution - project root style ────────────────────────────

    fun testResolveProjectRootStyleMapping() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote      "assign01_info.cmake")
            set(RollinTrain_MS1 "assign02_info_ms1.cmake")
            set(RollinTrain_MS2 "assign02_info_ms2.cmake")
            set(LimeLight       "assign03_info.cmake")
        """.trimIndent())

        val result = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "DonQuixote"
        )

        assertEquals("assign01_info.cmake", result)
    }

    fun testResolveProjectRootStyleMappingThirdEntry() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote      "assign01_info.cmake")
            set(RollinTrain_MS1 "assign02_info_ms1.cmake")
            set(RollinTrain_MS2 "assign02_info_ms2.cmake")
            set(LimeLight       "assign03_info.cmake")
        """.trimIndent())

        val result = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "RollinTrain_MS2"
        )

        assertEquals("assign02_info_ms2.cmake", result)
    }

    fun testResolveProjectRootStyleMappingFourthEntry() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote      "assign01_info.cmake")
            set(RollinTrain_MS1 "assign02_info_ms1.cmake")
            set(RollinTrain_MS2 "assign02_info_ms2.cmake")
            set(LimeLight       "assign03_info.cmake")
        """.trimIndent())

        val result = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "LimeLight"
        )

        assertEquals("assign03_info.cmake", result)
    }

    // ── Successful resolution - mixed styles ──────────────────────────────────

    fun testResolveMixedStyleMapping() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote      "CS370_Assign01_Fa25/assignment_info.cmake")
            set(RollinTrain_MS1 "assign02_info_ms1.cmake")
            set(RollinTrain_MS2 "assign02_info_ms2.cmake")
        """.trimIndent())

        val subdirResult = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "DonQuixote"
        )
        val rootResult = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "RollinTrain_MS1"
        )

        assertEquals("CS370_Assign01_Fa25/assignment_info.cmake", subdirResult)
        assertEquals("assign02_info_ms1.cmake",                        rootResult)
    }

    // ── Quoted and unquoted values ────────────────────────────────────────────

    fun testResolveQuotedValue() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote "CS370_Assign01_Fa25/assignment_info.cmake")
        """.trimIndent())

        val result = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "DonQuixote"
        )

        assertEquals("CS370_Assign01_Fa25/assignment_info.cmake", result)
    }

    fun testResolveUnquotedValue() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote CS370_Assign01_Fa25/assignment_info.cmake)
        """.trimIndent())

        val result = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "DonQuixote"
        )

        assertEquals("CS370_Assign01_Fa25/assignment_info.cmake", result)
    }

    // ── Comment lines are ignored ─────────────────────────────────────────────

    fun testResolveIgnoresCommentLines() {
        writeMappingFile("assignment_info_mapping.cmake", """
            ############################################################
            # Mappings from:
            # Run Configuration names -> Assignment specific info files
            ############################################################
            set(DonQuixote      "CS370_Assign01_Fa25/assignment_info.cmake")
            set(RollinTrain_MS1 "CS370_Assign02_Fa25/assignment_info_ms1.cmake")
            set(RollinTrain_MS2 "CS370_Assign02_Fa25/assignment_info_ms2.cmake")
        """.trimIndent())

        val result = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "DonQuixote"
        )

        assertEquals("CS370_Assign01_Fa25/assignment_info.cmake", result)
    }

    // ── Missing mapping file ──────────────────────────────────────────────────

    fun testResolveThrowsWhenMappingFileNotFound() {
        assertThrows(IllegalStateException::class.java) {
            AssignmentMappingService(project).resolve(
                "nonexistent_mapping.cmake",
                "DonQuixote"
            )
        }
    }

    fun testResolveRejectsMappingFilenameOutsideProject() {
        val outsideFile = File(projectDir.parentFile, "${projectDir.name}-outside-mapping.cmake")
        outsideFile.writeText("set(DonQuixote assignment_info.cmake)")

        try {
            var exception: IllegalStateException? = null
            try {
                AssignmentMappingService(project).resolve("../${outsideFile.name}", "DonQuixote")
            } catch (e: IllegalStateException) {
                exception = e
            }
            assertNotNull(exception)
            assertTrue(exception!!.message?.contains("relative to") == true)
        } finally {
            outsideFile.delete()
        }
    }

    fun testResolveRejectsAbsoluteMappingFilename() {
        val outsideFile = File(projectDir.parentFile, "${projectDir.name}-absolute-mapping.cmake")
        outsideFile.writeText("set(DonQuixote assignment_info.cmake)")

        var exception: IllegalStateException? = null
        try {
            try {
                AssignmentMappingService(project).resolve(outsideFile.absolutePath, "DonQuixote")
            } catch (e: IllegalStateException) {
                exception = e
            }
        } finally {
            outsideFile.delete()
        }
        assertNotNull(exception)
        assertTrue(exception!!.message?.contains("relative to") == true)
    }

    fun testResolveRejectsMappingFileSymlinkOutsideProject() {
        val outsideDir = Files.createTempDirectory("marmoset-mapping-outside")
        val outsideFile = outsideDir.resolve("mapping.cmake")
        Files.writeString(outsideFile, "set(DonQuixote assignment_info.cmake)")
        val symlink = projectDir.toPath().resolve("external_mapping.cmake")
        Files.createSymbolicLink(symlink, outsideFile)

        try {
            assertThrows(IllegalStateException::class.java) {
                AssignmentMappingService(project).resolve("external_mapping.cmake", "DonQuixote")
            }
        } finally {
            Files.deleteIfExists(symlink)
            Files.deleteIfExists(outsideFile)
            Files.deleteIfExists(outsideDir)
        }
    }

    fun testResolveRejectsMappedAssignmentInfoPathOutsideProject() {
        val outsideFile = File(projectDir.parentFile, "${projectDir.name}-outside-info.cmake")
        outsideFile.writeText("set(COURSE_NAME CS350)")
        File(projectDir, "assignment_info_mapping.cmake")
            .writeText("set(DonQuixote ../${outsideFile.name})")

        try {
            assertThrows(IllegalStateException::class.java) {
                AssignmentMappingService(project).resolve("assignment_info_mapping.cmake", "DonQuixote")
            }
        } finally {
            outsideFile.delete()
        }
    }

    fun testResolveRejectsAbsoluteMappedAssignmentInfoPath() {
        val outsideFile = File(projectDir.parentFile, "${projectDir.name}-absolute-info.cmake")
        outsideFile.writeText("set(COURSE_NAME CS350)")
        File(projectDir, "assignment_info_mapping.cmake")
            .writeText("set(DonQuixote ${outsideFile.absolutePath})")

        try {
            var exception: IllegalStateException? = null
            try {
                AssignmentMappingService(project).resolve("assignment_info_mapping.cmake", "DonQuixote")
            } catch (e: IllegalStateException) {
                exception = e
            }
            assertNotNull(exception)
            assertTrue(exception!!.message?.contains("relative to") == true)
        } finally {
            outsideFile.delete()
        }
    }

    fun testResolveRejectsMappedAssignmentInfoSymlinkOutsideProject() {
        val outsideDir = Files.createTempDirectory("marmoset-info-outside")
        val outsideFile = outsideDir.resolve("assignment_info.cmake")
        Files.writeString(outsideFile, "set(COURSE_NAME CS350)")
        val assignmentDir = projectDir.toPath().resolve("assignment")
        Files.createDirectories(assignmentDir)
        Files.createSymbolicLink(assignmentDir.resolve("assignment_info.cmake"), outsideFile)
        File(projectDir, "assignment_info_mapping.cmake")
            .writeText("set(DonQuixote assignment/assignment_info.cmake)")

        try {
            assertThrows(IllegalStateException::class.java) {
                AssignmentMappingService(project).resolve("assignment_info_mapping.cmake", "DonQuixote")
            }
        } finally {
            Files.deleteIfExists(assignmentDir.resolve("assignment_info.cmake"))
            Files.deleteIfExists(assignmentDir)
            Files.deleteIfExists(outsideFile)
            Files.deleteIfExists(outsideDir)
        }
    }

    // ── Run configuration name not found ─────────────────────────────────────

    fun testResolveThrowsWhenRunConfigNotFound() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote      "CS370_Assign01_Fa25/assignment_info.cmake")
            set(RollinTrain_MS1 "CS370_Assign02_Fa25/assignment_info_ms1.cmake")
            set(RollinTrain_MS2 "CS370_Assign02_Fa25/assignment_info_ms2.cmake")
        """.trimIndent())

        assertThrows(IllegalStateException::class.java) {
            AssignmentMappingService(project).resolve(
                "assignment_info_mapping.cmake",
                "NonExistentRunConfig"
            )
        }
    }

    fun testResolveThrowsWhenRunConfigNameIsCaseSensitive() {
        writeMappingFile("assignment_info_mapping.cmake", """
            set(DonQuixote "CS370_Assign01_Fa25/assignment_info.cmake")
        """.trimIndent())

        // run config names are case-sensitive - "donquixote" should not match "DonQuixote"
        assertThrows(IllegalStateException::class.java) {
            AssignmentMappingService(project).resolve(
                "assignment_info_mapping.cmake",
                "donquixote"
            )
        }
    }

    fun testResolveErrorMessageContainsRunConfigName() {
        writeMappingFile("assignment_info_mapping.cmake", """
        set(DonQuixote "CS370_Assign01_Fa25/assignment_info.cmake")
    """.trimIndent())

        var exception: IllegalStateException? = null
        try {
            AssignmentMappingService(project).resolve(
                "assignment_info_mapping.cmake",
                "NonExistentRunConfig"
            )
        } catch (e: IllegalStateException) {
            exception = e
        }

        assertNotNull("Expected IllegalStateException to be thrown", exception)
        assertTrue(exception!!.message?.contains("NonExistentRunConfig") == true)
    }

    fun testResolveErrorMessageContainsMappingFilename() {
        writeMappingFile("assignment_info_mapping.cmake", """
        set(DonQuixote "CS370_Assign01_Fa25/assignment_info.cmake")
    """.trimIndent())

        var exception: IllegalStateException? = null
        try {
            AssignmentMappingService(project).resolve(
                "assignment_info_mapping.cmake",
                "NonExistentRunConfig"
            )
        } catch (e: IllegalStateException) {
            exception = e
        }

        assertNotNull("Expected IllegalStateException to be thrown", exception)
        assertTrue(exception!!.message?.contains("assignment_info_mapping.cmake") == true)
    }

    // ── Empty mapping file ────────────────────────────────────────────────────

    fun testResolveThrowsWhenMappingFileIsEmpty() {
        writeMappingFile("assignment_info_mapping.cmake", "")

        assertThrows(IllegalStateException::class.java) {
            AssignmentMappingService(project).resolve(
                "assignment_info_mapping.cmake",
                "DonQuixote"
            )
        }
    }

    // ── Large mapping file ────────────────────────────────────────────────────

    fun testResolveLargeMappingFile() {
        val entries = (1..20).joinToString("\n") { i ->
            """set(Assignment${i.toString().padStart(2, '0')} "CS370_Assign${i.toString().padStart(2, '0')}_Fa25/assignment_info.cmake")"""
        }
        writeMappingFile("assignment_info_mapping.cmake", entries)

        val result = AssignmentMappingService(project).resolve(
            "assignment_info_mapping.cmake",
            "Assignment15"
        )

        assertEquals("CS370_Assign15_Fa25/assignment_info.cmake", result)
    }
}