package com.phoneuse.bridge.shizuku

/**
 * Strict allowlist validator for Shizuku shell execution.
 * Defense-in-depth: runs both client-side and inside [ShizukuShellService] (UserService).
 * No arbitrary shell (`sh -c`), no metacharacters, no file deletion, no package install/uninstall.
 */
object ShizukuCommandValidator {
    private val packageRegex = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$""")
    private val intRegex = Regex("""^-?[0-9]{1,5}$""")
    private val componentRegex = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+/[a-zA-Z0-9_.$]+$""")
    private val metaCharRegex = Regex("[;&|`$<>\n\r]")

    private val allowedKeyEvents = setOf(
        "3",   // HOME
        "4",   // BACK
        "24",  // VOLUME_UP
        "25",  // VOLUME_DOWN
        "66",  // ENTER
        "82",  // MENU
        "187", // APP_SWITCH (RECENTS)
    )

    sealed interface Result {
        data class Allowed(val argv: List<String>) : Result
        data class Denied(val reason: String) : Result
    }

    fun validate(argv: List<String>): Result {
        if (argv.isEmpty()) return Result.Denied("Empty command")
        if (argv.size > 16) return Result.Denied("Too many arguments")
        for (arg in argv) {
            if (arg.isEmpty() || arg.length > 256 || arg.contains('\u0000') || metaCharRegex.containsMatchIn(arg)) {
                return Result.Denied("Disallowed character or empty argument")
            }
        }

        return when (argv[0]) {
            "wm" -> {
                if (argv.size == 2 && argv[1] == "size") Result.Allowed(argv)
                else Result.Denied("Only 'wm size' is allowlisted")
            }
            "uiautomator" -> {
                val fixedPath = "/data/local/tmp/luimas_ui.xml"
                when {
                    argv.size == 3 && argv[1] == "dump" && argv[2] == "/dev/tty" -> Result.Allowed(argv)
                    argv.size == 3 && argv[1] == "dump" && argv[2] == fixedPath -> Result.Allowed(argv)
                    argv.size == 4 && argv[1] == "dump" && argv[2] == "--compressed" && argv[3] == fixedPath -> Result.Allowed(argv)
                    else -> Result.Denied("Only 'uiautomator dump /dev/tty' or fixed path '$fixedPath' is allowlisted")
                }
            }
            "cat" -> {
                if (argv.size == 2 && (argv[1] == "/data/local/tmp/luimas_ui.xml" || argv[1] == "/proc/meminfo")) {
                    Result.Allowed(argv)
                } else {
                    Result.Denied("Only reading '/data/local/tmp/luimas_ui.xml' or '/proc/meminfo' is allowlisted")
                }
            }
            "dumpsys" -> {
                if (argv.size == 3 && argv[1] == "window" && (argv[2] == "displays" || argv[2] == "windows")) {
                    Result.Allowed(argv)
                } else if (argv.size == 3 && argv[1] == "activity" && (argv[2] == "activities" || argv[2] == "top")) {
                    Result.Allowed(argv)
                } else if (argv.size == 2 && (argv[1] == "activity" || argv[1] == "battery")) {
                    Result.Allowed(argv)
                } else {
                    Result.Denied("Only read-only 'dumpsys window displays|windows', 'dumpsys activity [activities|top]', or 'dumpsys battery' is allowlisted")
                }
            }
            "df" -> {
                if (argv.size == 2 && argv[1] == "-h") Result.Allowed(argv)
                else Result.Denied("Only 'df -h' is allowlisted")
            }
            "pm" -> {
                val allowedList = (argv.size == 3 && argv[1] == "list" && argv[2] == "packages") ||
                    (argv.size == 4 && argv[1] == "list" && argv[2] == "packages" && (argv[3] == "-3" || argv[3] == "-s"))
                if (allowedList) Result.Allowed(argv)
                else Result.Denied("Only 'pm list packages [-3|-s]' is allowlisted")
            }
            "getprop" -> {
                val allowedProps = setOf("ro.build.version.release", "ro.product.model")
                if (argv.size == 2 && argv[1] in allowedProps) Result.Allowed(argv)
                else Result.Denied("Only allowlisted read-only getprop keys are permitted")
            }
            "ip" -> {
                if (argv.size == 2 && argv[1] == "addr") Result.Allowed(argv)
                else Result.Denied("Only 'ip addr' is allowlisted")
            }
            "screencap" -> {
                if (argv.size == 2 && argv[1] == "-p") Result.Allowed(argv)
                else Result.Denied("Only 'screencap -p' is allowlisted")
            }
            "input" -> validateInput(argv)
            "am" -> validateAm(argv)
            "cmd" -> validateCmd(argv)
            "monkey" -> Result.Denied("monkey is disabled; use 'am start' with resolved launcher component")
            else -> Result.Denied("Command '${argv[0]}' is not in the Shizuku allowlist")
        }
    }

    private fun validateInput(argv: List<String>): Result {
        if (argv.size < 3) return Result.Denied("Incomplete input command")
        return when (argv[1]) {
            "tap" -> {
                if (argv.size == 4 && isCoord(argv[2]) && isCoord(argv[3])) Result.Allowed(argv)
                else Result.Denied("input tap requires two integer coordinates 0..10000")
            }
            "swipe" -> {
                if (argv.size in 6..7 &&
                    isCoord(argv[2]) && isCoord(argv[3]) &&
                    isCoord(argv[4]) && isCoord(argv[5]) &&
                    (argv.size == 6 || (intRegex.matches(argv[6]) && argv[6].toInt() in 50..5000))
                ) Result.Allowed(argv)
                else Result.Denied("input swipe requires 4 coordinates and optional duration 50..5000ms")
            }
            "keyevent" -> {
                if (argv.size == 3 && argv[2] in allowedKeyEvents) Result.Allowed(argv)
                else Result.Denied("Key event '${argv[2]}' is not allowlisted")
            }
            else -> Result.Denied("input subcommand '${argv[1]}' is not allowlisted")
        }
    }

    private fun validateAm(argv: List<String>): Result {
        if (argv.size == 4 && argv[1] == "start" && argv[2] == "-n" && componentRegex.matches(argv[3])) {
            return Result.Allowed(argv)
        }
        if (argv.size == 6 && argv[1] == "start" && argv[2] == "-a" &&
            argv[3] == "android.intent.action.MAIN" && argv[4] == "-p" && packageRegex.matches(argv[5])
        ) {
            return Result.Allowed(argv)
        }
        return Result.Denied("Only safe 'am start -n <component>' or 'am start -a android.intent.action.MAIN -p <package>' is allowlisted")
    }

    private fun validateCmd(argv: List<String>): Result {
        if (argv.size == 5 && argv[1] == "package" && argv[2] == "resolve-activity" &&
            argv[3] == "--brief" && packageRegex.matches(argv[4])
        ) {
            return Result.Allowed(argv)
        }
        return Result.Denied("Only 'cmd package resolve-activity --brief <package>' is allowlisted")
    }

    private fun isCoord(s: String): Boolean {
        if (!intRegex.matches(s)) return false
        val v = s.toIntOrNull() ?: return false
        return v in 0..10_000
    }
}
