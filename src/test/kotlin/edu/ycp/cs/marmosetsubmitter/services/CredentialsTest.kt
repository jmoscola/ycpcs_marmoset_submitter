package edu.ycp.cs.marmosetsubmitter.services

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class CredentialsTest : BasePlatformTestCase() {

    fun testToStringRedactsPassword() {
        val password = "s3cret"
        val credentials = MarmosetCredentials("student", password)

        val result = credentials.toString()

        assertEquals("MarmosetCredentials(username=student, password=<redacted>)", result)
        assertFalse(result.contains(password))
    }
}