package com.localskydive.agent

import com.localskydive.agent.tools.ShizukuCommandPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuCommandPolicyTest {

    @Test
    fun flagDontSuppressAccessibilityServicesEqualsOne() {
        assertEquals(1, ShizukuCommandPolicy.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    }

    @Test
    fun rejectsBlankCommands() {
        val blank = ShizukuCommandPolicy.validate("")
        val spaces = ShizukuCommandPolicy.validate("   \t\n  ")
        assertTrue(blank is ShizukuCommandPolicy.ShellValidationResult.Blocked)
        assertTrue(spaces is ShizukuCommandPolicy.ShellValidationResult.Blocked)
        assertEquals(
            ShizukuCommandPolicy.EMPTY_BLOCK_REASON,
            (blank as ShizukuCommandPolicy.ShellValidationResult.Blocked).reason
        )
    }

    @Test
    fun rejectsUiAutomatorCaseInsensitiveAndEmbedded() {
        val cases = listOf(
            "uiautomator dump",
            "UIAUTOMATOR dump /sdcard/window.xml",
            "echo ok | uiautomator dump /dev/tty",
            "sleep 1; /system/bin/UiAutomator events"
        )
        for (cmd in cases) {
            val res = ShizukuCommandPolicy.validate(cmd)
            assertTrue("Expected Blocked for: $cmd", res is ShizukuCommandPolicy.ShellValidationResult.Blocked)
            assertEquals(
                ShizukuCommandPolicy.UIAUTOMATOR_BLOCK_REASON,
                (res as ShizukuCommandPolicy.ShellValidationResult.Blocked).reason
            )
        }
    }

    @Test
    fun rejectsAllBlockedShellPatterns() {
        val destructive = listOf(
            "rm -rf /sdcard/tmp",
            "rm\t/data/local/tmp/file",
            "rmdir /sdcard/foo",
            "mkfs.ext4 /dev/block/sda",
            "dd if=/dev/zero of=/dev/block/sda",
            "reboot",
            "shutdown -h now",
            "pm uninstall com.example.app",
            "pm clear com.example.app",
            "reboot recovery",
            "fastboot oem unlock",
            "wipe data",
            "input stylus swipe 100 100 300 300 120; wipe data",
            "format /data",
            "su -c id",
            "passwd root",
            "chmod 777 /system"
        )
        for (cmd in destructive) {
            val res = ShizukuCommandPolicy.validate(cmd)
            assertTrue("Expected Blocked for: $cmd", res is ShizukuCommandPolicy.ShellValidationResult.Blocked)
            assertEquals(
                ShizukuCommandPolicy.DESTRUCTIVE_BLOCK_REASON,
                (res as ShizukuCommandPolicy.ShellValidationResult.Blocked).reason
            )
        }
    }

    @Test
    fun allowsSafeShellCommands() {
        val safe = listOf(
            "dumpsys window displays",
            "settings get global animator_duration_scale",
            "input stylus swipe 100 100 300 300 120"
        )
        for (cmd in safe) {
            val res = ShizukuCommandPolicy.validate("  $cmd  ")
            assertTrue("Expected Allowed for: $cmd", res is ShizukuCommandPolicy.ShellValidationResult.Allowed)
            assertEquals(cmd, (res as ShizukuCommandPolicy.ShellValidationResult.Allowed).clean)
        }
    }
}
