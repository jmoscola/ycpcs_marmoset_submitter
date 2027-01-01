package edu.ycp.cs.marmosetsubmitter.services

/**
 * Data class representing the user's Marmoset login credentials.
 *
 * @property username The student's Marmoset campus UID.
 * @property password The student's Marmoset password.
 */
data class MarmosetCredentials(val username: String, val password: String) {
    /**
     * override the default toString method with a redacted password field to prevent the
     * accidental leak of the password
     */
    override fun toString(): String = "MarmosetCredentials(username=$username, password=<redacted>)"
}