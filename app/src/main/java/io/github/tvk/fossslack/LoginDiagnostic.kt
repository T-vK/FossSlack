package io.github.tvk.fossslack

internal enum class LoginStage(val label: String) {
    WORKSPACE("auth.findTeam"),
    PASSWORD("auth.signin"),
    VERIFICATION("auth.signin (PIN)"),
    SESSION("auth.test"),
    STORAGE("Android Keystore"),
}

/** Store only a short machine code. Neither the raw response nor the form survives here. */
internal class LoginDiagnostic(val stage: LoginStage, reason: String, status: Int? = null) {
    val summary: String = listOfNotNull(
        stage.label,
        status?.takeIf { it in 100..599 }?.let { "HTTP $it" },
        reason.takeIf { isCode(it) } ?: "unrecognized_error",
    ).joinToString(" · ")

    companion object {
        private val machineCode = Regex("[a-z]{2,24}(?:_[a-z]{1,24}){1,6}")
        private val singleWords = setOf(
            "offline", "ratelimited", "unavailable", "unknown", "timeout", "unauthorized", "forbidden", "restricted",
        )

        private fun isCode(value: String) = value.length <= 60 && !value.startsWith("xox") &&
            (value in singleWords || machineCode.matches(value))

        // Only Slack's error field is eligible. Suppress even a code-shaped echo of a form value.
        fun fromSlack(stage: LoginStage, error: String, status: Int, details: LoginDetails): LoginDiagnostic {
            val workspace = workspaceHost(details.workspace)?.substringBefore('.')
            val name = details.email.trim().substringBefore('@')
            val password = details.password.trim()
            val reflected = (password.isNotEmpty() && error.contains(password, ignoreCase = true)) ||
                listOfNotNull(workspace, name).any { value ->
                    if (value.length >= 3) error.contains(value, ignoreCase = true)
                    else error.split('_').any { it.equals(value, ignoreCase = true) }
                }
            return LoginDiagnostic(stage, if (reflected) "unrecognized_error" else error, status)
        }
    }
}

internal class LoginError(code: String, val diagnostic: LoginDiagnostic, retrySeconds: Int? = null) :
    SlackError(code, retrySeconds)

internal class LoginProblem(val message: Int, val diagnostic: LoginDiagnostic)
