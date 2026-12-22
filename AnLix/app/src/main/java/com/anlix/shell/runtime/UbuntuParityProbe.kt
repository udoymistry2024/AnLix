package com.anlix.shell.runtime

/**
 * Generates and interprets the in-container "System check" probe.
 *
 * Every check runs inside the guest, so it measures what the user actually gets —
 * a bind that the app configured but PRoot refused to apply still shows up here as
 * missing. Pure by design: no Context, no process, so the parsing is unit testable.
 */
object UbuntuParityProbe {

    data class Check(val label: String, val test: String)

    val CHECKS: List<Check> = listOf(
        Check("/sys is visible", "[ -d /sys/devices ]"),
        Check("/storage is visible", "[ -d /storage ]"),
        Check("/mnt is writable", "[ -d /mnt ] && [ -w /mnt ]"),
        Check("hostname is anlix", "[ \"\$HOSTNAME\" = anlix ]"),
        Check("timezone is set", "[ -n \"\$TZ\" ] && [ -e /usr/share/zoneinfo/\"\$TZ\" ]"),
        Check("localtime is linked", "[ -e /etc/localtime ]"),
        Check("runtime dir exists", "[ -d /run/user/1000 ]"),
        Check("home is writable", "[ -w /home/ubuntu ]"),
        Check("nano available", "[ -x /usr/bin/nano ]"),
        Check("less available", "[ -x /usr/bin/less ]"),
        Check("git available", "[ -x /usr/bin/git ]"),
        Check("gpg available", "[ -x /usr/bin/gpg ]"),
        Check(
            "package index present",
            "[ \"\$(ls -A /var/lib/apt/lists 2>/dev/null | grep -vc -e '^lock\$' -e '^partial\$')\" -gt 0 ]"
        ),
        Check("apt usable", "command -v apt-get >/dev/null 2>&1"),
        Check("anlix bridge installed", "[ -x /usr/local/bin/anlix ]")
    )

    const val PASS_PREFIX = "ANLIXCHK|PASS|"
    const val FAIL_PREFIX = "ANLIXCHK|FAIL|"

    /** One shell script that prints a prefixed verdict per check. */
    fun script(): String = buildString {
        append("set -u\n")
        CHECKS.forEach { check ->
            append("if ")
            append(check.test)
            append(" >/dev/null 2>&1; then echo '")
            append(PASS_PREFIX)
            append(check.label)
            append("' ; else echo '")
            append(FAIL_PREFIX)
            append(check.label)
            append("' ; fi\n")
        }
    }

    data class Result(val label: String, val passed: Boolean)

    /** Ignores terminal noise; only recognises our own prefixed lines. */
    fun parse(output: String): List<Result> =
        output.lineSequence().mapNotNull { raw ->
            val line = raw.trim()
            when {
                line.startsWith(PASS_PREFIX) ->
                    Result(line.removePrefix(PASS_PREFIX), true)
                line.startsWith(FAIL_PREFIX) ->
                    Result(line.removePrefix(FAIL_PREFIX), false)
                else -> null
            }
        }.toList()

    fun failedChecks(output: String): List<String> =
        parse(output).filterNot { it.passed }.map { it.label }

    fun summarize(output: String): String = summarize(parse(output))

    fun summarize(results: List<Result>): String {
        if (results.isEmpty()) return "No result"
        val passed = results.count { it.passed }
        return "$passed/${results.size} checks passed"
    }

    fun isHealthy(output: String): Boolean {
        val results = parse(output)
        return results.isNotEmpty() && results.all { it.passed }
    }
}
