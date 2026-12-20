// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer;

import android.Manifest;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;

/** Black-box UI checks against the minified app. No references that keep app code alive in R8. */
public final class MinifiedSmokeTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final UiAutomation ui = instrumentation.getUiAutomation();

    @Test public void listOpenAndStartShell() throws Exception {
        Context app = instrumentation.getTargetContext();
        // Only run on a fresh install. Never replace a user's persisted workspace.
        File workspace = new File(app.getFilesDir(), "workspace.json");
        assertTrue("Expected a clean emulator", workspace.createNewFile());
        File folder = Files.createTempDirectory(app.getFilesDir().toPath(), "smoke").toFile();
        Files.write(new File(folder, "sample.txt").toPath(), "first\nsecond\nthird".getBytes(StandardCharsets.UTF_8));
        String state = "{\"tabs\":[{\"id\":\"smoke\",\"location\":"
                + "{\"k\":\"local\",\"path\":\"" + folder.getCanonicalPath() + "\"}}]}";
        Files.write(workspace.toPath(), state.getBytes(StandardCharsets.UTF_8));
        ui.grantRuntimePermission(app.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        Intent launch = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
        assertNotNull(launch);
        instrumentation.startActivitySync(launch);

        click("sample.txt");
        await("3 lines", false);
        click("Close");
        click("Terminal");
        // Only the running zsh reports cwd on the PTY side channel.
        await(folder.getCanonicalPath(), true);
    }

    private void click(String label) {
        AccessibilityNodeInfo node = await(label, true);
        while (node != null && !node.isClickable()) node = node.getParent();
        assertNotNull("No clickable control for " + label, node);
        assertTrue("Could not click " + label, node.performAction(AccessibilityNodeInfo.ACTION_CLICK));
    }

    private AccessibilityNodeInfo await(String label, boolean exact) {
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        do {
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            if (root != null) {
                AccessibilityNodeInfo match = find(root, label, exact);
                if (match != null) return match;
            }
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Timed out waiting for " + label);
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, String label, boolean exact) {
        if (node.isVisibleToUser() && (label.equals(String.valueOf(node.getContentDescription()))
                || (exact ? label.equals(String.valueOf(node.getText()))
                          : String.valueOf(node.getText()).contains(label)))) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo match = find(child, label, exact);
            if (match != null) return match;
        }
        return null;
    }
}
