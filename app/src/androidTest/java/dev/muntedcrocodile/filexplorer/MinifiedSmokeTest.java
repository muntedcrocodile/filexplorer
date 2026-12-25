// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** Black-box UI checks against the minified app. No references that keep app code alive in R8. */
public final class MinifiedSmokeTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final UiAutomation ui = instrumentation.getUiAutomation();

    /** IcuPatternTest keeps this list equal to the app's sources. */
    @Test public void fixedPatternsCompileOnAndroid() throws Exception {
        List<String> patterns;
        try (InputStream in = instrumentation.getContext().getAssets().open("fixed-patterns.txt")) {
            patterns = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        }
        assertTrue("Only " + patterns.size() + " patterns", patterns.size() > 20);
        for (String pattern : patterns) {
            Pattern.compile(pattern);
            Pattern.compile(pattern, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        }
    }

    @Test public void listOpenSearchAndStartShell() throws Exception {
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
        click("Search here");
        type("Containing text (optional)", "second");
        click("Search");
        await("1 found", false);
        click("\u2715"); // The search screen's close mark.
        click("Terminal");
        // Only the running zsh reports cwd on the PTY side channel.
        await(folder.getCanonicalPath(), true);
    }

    private void click(String label) {
        // A label can also be plain text elsewhere, such as the search screen's title.
        AccessibilityNodeInfo node = await(label, true, true);
        assertTrue("Could not click " + label, node.performAction(AccessibilityNodeInfo.ACTION_CLICK));
    }

    /** Fills the text field with this label, scrolling to it first. */
    private void type(String label, String text) {
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        do {
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            AccessibilityNodeInfo field = root == null ? null : find(root, label, true, false);
            while (field != null && !field.isEditable()) field = field.getParent();
            if (field != null) {
                Bundle value = new Bundle();
                value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                assertTrue("Could not type into " + label, field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value));
                return;
            }
            AccessibilityNodeInfo list = root == null ? null : scrollable(root);
            if (list != null) list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Timed out waiting for field " + label + screen());
    }

    private static AccessibilityNodeInfo scrollable(AccessibilityNodeInfo node) {
        if (node.isVisibleToUser() && node.isScrollable()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            AccessibilityNodeInfo match = child == null ? null : scrollable(child);
            if (match != null) return match;
        }
        return null;
    }

    private AccessibilityNodeInfo await(String label, boolean exact) {
        return await(label, exact, false);
    }

    private AccessibilityNodeInfo await(String label, boolean exact, boolean clickable) {
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        do {
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            if (root != null) {
                AccessibilityNodeInfo match = find(root, label, exact, clickable);
                if (match != null) return match;
            }
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Timed out waiting for " + label + screen());
    }

    /**
     * What a timed-out wait was looking at: the active window, every window on screen and the app's
     * main thread, which tells a system dialog on top from a screen that never loaded and from a
     * stuck main thread. Only the app's and the system dialogs' text is included, so a run on a
     * real phone cannot log other apps' content.
     */
    private String screen() {
        StringBuilder out = new StringBuilder();
        try {
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            out.append("\nActive window: ");
            if (root == null) out.append("none");
            else describe(root, out);
            // Listing windows needs a flag. Set only now, so passing runs behave as before.
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            ui.setServiceInfo(info);
            SystemClock.sleep(1_000);
            for (AccessibilityWindowInfo window : ui.getWindows()) {
                out.append("\nWindow type ").append(window.getType())
                        .append(window.isActive() ? " active" : "").append(window.isFocused() ? " focused" : "").append(": ");
                AccessibilityNodeInfo top = window.getRoot();
                if (top == null) out.append("no content");
                else describe(top, out);
            }
        } catch (RuntimeException e) {
            out.append("\nCould not read the screen: ").append(e);
        }
        // Instrumentation runs in the app's process.
        out.append("\nMain thread:");
        for (StackTraceElement frame : Looper.getMainLooper().getThread().getStackTrace()) out.append("\n    ").append(frame);
        return out.toString();
    }

    private void describe(AccessibilityNodeInfo root, StringBuilder out) {
        String name = String.valueOf(root.getPackageName());
        out.append(name);
        if (name.equals(instrumentation.getTargetContext().getPackageName()) || name.equals("android")) texts(root, out);
    }

    private static void texts(AccessibilityNodeInfo node, StringBuilder out) {
        if (out.length() > 4_000) return;
        if (node.isVisibleToUser()) {
            if (node.getText() != null) out.append(" | ").append(node.getText());
            if (node.getContentDescription() != null) out.append(" | [").append(node.getContentDescription()).append(']');
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) texts(child, out);
        }
    }

    /** The first match, or if {@code clickable} the closest clickable node around a match. */
    private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, String label, boolean exact, boolean clickable) {
        if (node.isVisibleToUser() && (label.equals(String.valueOf(node.getContentDescription()))
                || (exact ? label.equals(String.valueOf(node.getText()))
                          : String.valueOf(node.getText()).contains(label)))) {
            AccessibilityNodeInfo match = node;
            while (clickable && match != null && !match.isClickable()) match = match.getParent();
            if (match != null) return match;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo match = find(child, label, exact, clickable);
            if (match != null) return match;
        }
        return null;
    }
}
