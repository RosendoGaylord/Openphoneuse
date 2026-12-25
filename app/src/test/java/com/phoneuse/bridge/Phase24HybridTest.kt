package com.phoneuse.bridge

import android.os.BatteryManager
import com.phoneuse.bridge.shizuku.ShizukuCommandValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase24HybridTest {

    @Test
    fun shizukuValidatorAllowsOnlyStrictReadOnlySystemCommands() {
        val allowed = listOf(
            listOf("dumpsys", "battery"),
            listOf("cat", "/proc/meminfo"),
            listOf("df", "-h"),
            listOf("pm", "list", "packages"),
            listOf("pm", "list", "packages", "-3"),
            listOf("pm", "list", "packages", "-s"),
            listOf("getprop", "ro.build.version.release"),
            listOf("getprop", "ro.product.model"),
            listOf("ip", "addr"),
        )
        for (cmd in allowed) {
            assertTrue("Expected allowed: $cmd", ShizukuCommandValidator.validate(cmd) is ShizukuCommandValidator.Result.Allowed)
        }

        val denied = listOf(
            listOf("sh", "-c", "dumpsys battery"),
            listOf("cat", "/data/data/com.termux/files/home/yiaho-cli/yiaho-cli.js"),
            listOf("cat", "/etc/passwd"),
            listOf("getprop", "ro.serialno"),
            listOf("pm", "uninstall", "com.openai.chatgpt"),
            listOf("pm", "list", "packages", ";id"),
            listOf("df", "-h", "/data/data"),
            listOf("ip", "route", "flush"),
            listOf("rm", "-rf", "/data/local/tmp"),
            listOf("dumpsys", "battery", "set", "level", "100"),
        )
        for (cmd in denied) {
            assertTrue("Expected denied: $cmd", ShizukuCommandValidator.validate(cmd) is ShizukuCommandValidator.Result.Denied)
        }
    }

    @Test
    fun structuredShellParsersExtractTypedFields() {
        val batOut = """
            Current Battery Service state:
              AC powered: false
              USB powered: true
              status: 2
              health: 2
              level: 82
              scale: 100
              voltage: 4180
              temperature: 315
        """.trimIndent()
        val (batSum, batFields) = StructuredShellBackend.parseOutput(ShellCapability.DUMPSYS_BATTERY, batOut)
        assertTrue(batSum.contains("82%"))
        assertEquals("82", batFields["percentage"])
        assertEquals("31.5", batFields["temperature_c"])
        assertEquals("usb", batFields["plugged"])

        val memOut = "MemTotal:       16384000 kB\nMemFree:         2048000 kB\nMemAvailable:    8192000 kB\n"
        val (memSum, memFields) = StructuredShellBackend.parseOutput(ShellCapability.PROC_MEMINFO, memOut)
        assertTrue(memSum.contains("RAM:"))
        assertEquals("16000", memFields["total_mb"])
        assertEquals("8000", memFields["available_mb"])

        val dfOut = "Filesystem      Size  Used Avail Use% Mounted on\n/dev/block/dm-5 224G  98G  126G  44% /data\n"
        val (dfSum, dfFields) = StructuredShellBackend.parseOutput(ShellCapability.DF_H, dfOut)
        assertTrue(dfSum.contains("126G available"))
        assertEquals("/data", dfFields["mount"])

        val pmOut = "package:com.oneplus.calculator\npackage:com.android.chrome\n"
        val (_, pmFields) = StructuredShellBackend.parseOutput(ShellCapability.PM_LIST_PACKAGES, pmOut)
        assertEquals("2", pmFields["count"])

        val ipOut = "1: lo: <LOOPBACK>\n    inet 127.0.0.1/8\n2: wlan0: <UP>\n    inet 192.168.1.42/24\n"
        val (ipSum, ipFields) = StructuredShellBackend.parseOutput(ShellCapability.IP_ADDR, ipOut)
        assertTrue(ipSum.contains("wlan0=192.168.1.42"))
        assertFalse(ipFields["interfaces"]!!.contains("lo="))
    }

    @Test
    fun shellOutputIsClippedAndRedacted() {
        val huge = "A".repeat(20_000)
        val (clipped, truncated) = StructuredShellBackend.clipOutput(huge, 1_024)
        assertTrue(truncated)
        assertTrue(clipped.length < 1_200)
        assertTrue(clipped.contains("truncated"))
    }

    @Test
    fun nativeBatteryParserFormatsFieldsAccurately() {
        val parsed = NativeDeviceInfoBackend.parseBatteryExtras(
            level = 76,
            scale = 100,
            statusInt = BatteryManager.BATTERY_STATUS_CHARGING,
            pluggedInt = BatteryManager.BATTERY_PLUGGED_AC,
            tempTenthsC = 324,
            healthInt = BatteryManager.BATTERY_HEALTH_GOOD,
            voltageMv = 4210,
        )
        assertEquals("76", parsed.fields["percentage"])
        assertEquals("true", parsed.fields["charging"])
        assertEquals("32.4", parsed.fields["temperature_c"])
        assertEquals("good", parsed.fields["health"])
        assertTrue(parsed.summary.contains("76%"))
        assertTrue(parsed.summary.contains("32.4°C"))
    }

    @Test
    fun hybridRouterRoutesLocalZeroAiTasksSafely() {
        val calcPlan = HybridExecutionRouter.routeLocal(
            "Open Calculator and calculate 256 multiplied by 48",
            resolveCalculator = { "com.oneplus.calculator" },
        )
        assertTrue(calcPlan is LocalRoutePlan.Calculate)
        val calc = calcPlan as LocalRoutePlan.Calculate
        assertEquals("256*48", calc.expression)
        assertEquals("12288", calc.expectedResult)
        assertEquals("com.oneplus.calculator", calc.calculatorPackage)

        val batPlan = HybridExecutionRouter.routeLocal("What is my battery percentage?")
        assertEquals(LocalRoutePlan.DeviceInfo("get_battery_info"), batPlan)

        val ramPlan = HybridExecutionRouter.routeLocal("How much RAM is available?")
        assertEquals(LocalRoutePlan.DeviceInfo("get_memory_info"), ramPlan)

        val storagePlan = HybridExecutionRouter.routeLocal("How much storage is available?")
        assertEquals(LocalRoutePlan.DeviceInfo("get_storage_info"), storagePlan)

        val androidPlan = HybridExecutionRouter.routeLocal("Which Android version am I using?")
        assertEquals(LocalRoutePlan.DeviceInfo("get_device_info"), androidPlan)

        val batSetPlan = HybridExecutionRouter.routeLocal("Open Battery settings and tell me my battery percentage")
        assertTrue(batSetPlan is LocalRoutePlan.BatterySettingsWithInfo)

        val chromePlan = HybridExecutionRouter.routeLocal("Open Chrome and search for the population of India")
        assertTrue(chromePlan is LocalRoutePlan.ChromeSearch)
        assertEquals("the population of India", (chromePlan as LocalRoutePlan.ChromeSearch).query)

        // Unsafe / non-arithmetic expressions must NOT match local eval.
        assertNull(HybridExecutionRouter.normalizeSpokenArithmetic("2+2; rm -rf /"))
        assertNull(HybridExecutionRouter.evalArithmetic("10/0"))
        assertEquals(12288.0, HybridExecutionRouter.evalArithmetic("(250+6)*48")!!, 0.0001)

        // Complex ambiguous task escalates to AI (null local plan).
        assertNull(HybridExecutionRouter.routeLocal("Find my last email from Alex and summarize the attachments"))
    }

    @Test
    fun phase24InfoActionsValidateStrictlyInProtocolRegistry() {
        val infoActions = listOf(
            "get_battery_info",
            "get_memory_info",
            "get_storage_info",
            "get_device_info",
            "get_network_info",
            "get_foreground_activity",
        )
        for (a in infoActions) {
            val okJson = """{"protocol":"LUIMAS_V1","task_id":"t_1","action":"$a","parameters":{}}"""
            assertTrue("Expected valid: $a", CommandParser.parseSingle(okJson) is CommandParseResult.Success)

            val badJson = """{"protocol":"LUIMAS_V1","task_id":"t_1","action":"$a","parameters":{"cmd":"id"}}"""
            assertTrue("Expected unknown param rejected: $a", CommandParser.parseSingle(badJson) is CommandParseResult.Rejected)
        }

        val okResolve = """{"protocol":"LUIMAS_V1","task_id":"t_2","action":"resolve_installed_app","parameters":{"query":"calculator"}}"""
        assertTrue(CommandParser.parseSingle(okResolve) is CommandParseResult.Success)

        val badResolve = """{"protocol":"LUIMAS_V1","task_id":"t_2","action":"resolve_installed_app","parameters":{}}"""
        assertTrue(CommandParser.parseSingle(badResolve) is CommandParseResult.Rejected)

        val prompt = BridgeActionRegistry.compactPromptCatalog()
        assertNotNull(prompt)
        assertTrue(prompt.contains("get_battery_info"))
        assertTrue(prompt.contains("resolve_installed_app"))
    }
}
