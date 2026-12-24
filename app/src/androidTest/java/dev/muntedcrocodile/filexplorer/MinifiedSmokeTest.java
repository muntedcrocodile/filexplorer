// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer;

import android.Manifest;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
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

    /** RE2/J never returns for some letters, depending on the platform's case mappings. */
    @Test public void caseInsensitiveLettersCompileOnAndroid() throws Exception {
        List<String> refused;
        try (InputStream in = instrumentation.getContext().getAssets().open("refused-folds.txt")) {
            refused = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        }
        AtomicInteger current = new AtomicInteger();
        Thread compiler = new Thread(() -> {
            for (int c = 0; c <= Character.MAX_CODE_POINT; c++) {
                if (Character.toLowerCase(c) == c && Character.toUpperCase(c) == c) continue;
                if (refused.contains(Integer.toHexString(c))) continue;
                current.set(c);
                com.google.re2j.Pattern.compile(new String(Character.toChars(c)), com.google.re2j.Pattern.CASE_INSENSITIVE);
            }
            current.set(-1);
        });
        compiler.setDaemon(true);
        compiler.start();
        compiler.join(60_000);
        assertEquals("Stuck or failed on U+" + Integer.toHexString(current.get()), -1, current.get());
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
        // Android's own regex engine would take years on this name, and could not be stopped.
        Files.write(new File(folder, "a".repeat(200)).toPath(), new byte[0]);
        // Has the name but not the text searched for below.
        Files.write(new File(folder, "sample.log").toPath(), "other".getBytes(StandardCharsets.UTF_8));
        click("Search here");
        type("Name", ".*.*.*.*.*.*=");
        choose("Regex");
        click("Search");
        await("Finished: 3 checked, 0 found", true);
        type("Name", "^sample[.]");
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
        throw new AssertionError("Timed out waiting for field " + label);
    }

    /** Selects the radio button in front of this label. */
    private void choose(String label) {
        await(label, true);
        AccessibilityNodeInfo[] last = new AccessibilityNodeInfo[1];
        assertTrue("No radio button for " + label, radioBefore(ui.getRootInActiveWindow(), label, last) && last[0] != null);
        assertTrue("Could not choose " + label, last[0].performAction(AccessibilityNodeInfo.ACTION_CLICK));
    }

    /** Leaves the last checkable node before the label in {@code last}. */
    private static boolean radioBefore(AccessibilityNodeInfo node, String label, AccessibilityNodeInfo[] last) {
        if (label.equals(String.valueOf(node.getText()))) return true;
        if (node.isCheckable()) last[0] = node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null && radioBefore(child, label, last)) return true;
        }
        return false;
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
        throw new AssertionError("Timed out waiting for " + label);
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
