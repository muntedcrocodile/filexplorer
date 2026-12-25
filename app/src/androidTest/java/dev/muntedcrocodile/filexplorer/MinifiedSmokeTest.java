// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** Black-box UI checks against the minified app. No references that keep app code alive in R8. */
public final class MinifiedSmokeTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final UiAutomation ui = instrumentation.getUiAutomation();
    private Activity activity;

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
        activity = instrumentation.startActivitySync(launch);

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
        throw timedOut("field " + label);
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
        throw timedOut(label);
    }

    /**
     * Records what a timed-out wait was looking at: the screen, the terminal, the main thread and
     * the app's log. The message has the text, because CI prints it. The files also have a picture
     * and more of the log. A run on a real phone records nothing of other apps.
     */
    private AssertionError timedOut(String label) {
        StringBuilder out = new StringBuilder("Timed out waiting for ").append(label);
        boolean ours = screen(out);
        // Instrumentation runs in the app's process.
        out.append("\nMain thread:");
        for (StackTraceElement frame : Looper.getMainLooper().getThread().getStackTrace()) out.append("\n    ").append(frame);
        terminal(out);
        String name = "smoke-" + System.currentTimeMillis();
        File folder = outputFolder();
        if (ours || Build.HARDWARE.equals("ranchu")) picture(new File(folder, name + ".png"), out);
        else out.append("\nNo picture, because another app may be in front.");
        String log = log();
        File file = new File(folder, name + ".txt");
        try {
            Files.write(file.toPath(), printable(out + "\nApp log:\n" + log).getBytes(StandardCharsets.UTF_8));
            out.append("\nSaved ").append(file);
        } catch (IOException | RuntimeException e) {
            out.append("\nCould not save ").append(file).append(": ").append(e);
        }
        out.append("\nEnd of the app log:\n").append(end(log, 200, 24_000));
        return new AssertionError(printable(out.toString()));
    }

    /**
     * Adds the active window and every window on screen, which tells a system dialog on top from a
     * screen that never loaded. Returns whether only the app and system dialogs are in front.
     */
    private boolean screen(StringBuilder out) {
        try {
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            out.append("\nActive window: ");
            boolean ours = false;
            if (root == null) out.append("none");
            else ours = describe(root, out);
            // Listing windows needs a flag. Set only now, so passing runs behave as before.
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            ui.setServiceInfo(info);
            SystemClock.sleep(1_000);
            for (AccessibilityWindowInfo window : ui.getWindows()) {
                out.append("\nWindow type ").append(window.getType())
                        .append(window.isActive() ? " active" : "").append(window.isFocused() ? " focused" : "").append(": ");
                AccessibilityNodeInfo top = window.getRoot();
                boolean own = false;
                if (top == null) out.append("no content");
                else own = describe(top, out);
                // The status bar is a system window. It counts only when it is pulled down.
                if (!own && (window.isActive() || window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION)) ours = false;
            }
            return ours;
        } catch (RuntimeException e) {
            out.append("\nCould not read the screen: ").append(e);
            return false;
        }
    }

    /** Adds the package and, only for the app and system dialogs, the text. Returns whether it is one of those. */
    private boolean describe(AccessibilityNodeInfo root, StringBuilder out) {
        String name = String.valueOf(root.getPackageName());
        out.append(name);
        boolean own = name.equals(instrumentation.getTargetContext().getPackageName()) || name.equals("android");
        if (own) texts(root, out);
        return own;
    }

    /** Adds the terminal's text, which accessibility does not see. The main thread owns it and may be stuck. */
    private void terminal(StringBuilder out) {
        if (activity == null) return;
        try {
            FutureTask<String> read = new FutureTask<>(() -> terminalText(activity.getWindow().getDecorView()));
            new Handler(Looper.getMainLooper()).post(read);
            String text = read.get(5, TimeUnit.SECONDS);
            if (text != null) out.append("\nTerminal:\n").append(end(text, 60, 6_000));
        } catch (Exception e) {
            out.append("\nCould not read the terminal: ").append(e);
        }
    }

    /** By name, since this test may not refer to app code. src/smoke/proguard-rules.pro keeps these names. */
    private static String terminalText(View view) throws ReflectiveOperationException {
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                String text = terminalText(group.getChildAt(i));
                if (text != null) return text;
            }
        } else if ("Terminal".contentEquals(String.valueOf(view.getContentDescription()))) {
            Object value = view;
            for (String getter : new String[] {"getSession", "getEmulator", "getScreen", "getTranscriptText"}) {
                if (value == null) return "Not started";
                value = value.getClass().getMethod(getter).invoke(value);
            }
            return String.valueOf(value);
        }
        return null;
    }

    private void picture(File file, StringBuilder out) {
        try {
            Bitmap picture = ui.takeScreenshot();
            if (picture == null) {
                out.append("\nThe system took no picture.");
                return;
            }
            try (OutputStream to = Files.newOutputStream(file.toPath())) {
                picture.compress(Bitmap.CompressFormat.PNG, 100, to);
            }
            out.append("\nSaved ").append(file);
        } catch (IOException | RuntimeException e) {
            out.append("\nCould not take a picture: ").append(e);
        }
    }

    /** The app's own log. Android gives an app no other lines. */
    private String log() {
        File file = new File(instrumentation.getTargetContext().getCacheDir(), "smoke-log.txt");
        try {
            Process logcat = new ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "3000")
                    .redirectErrorStream(true).redirectOutput(file).start();
            boolean done = logcat.waitFor(10, TimeUnit.SECONDS);
            if (!done) logcat.destroyForcibly();
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            return done ? text : text + "\nlogcat did not finish";
        } catch (IOException | InterruptedException | RuntimeException e) {
            return "Could not read the log: " + e;
        }
    }

    /** Gradle copies this folder to the computer. Without Gradle it is the app's own media folder. */
    private File outputFolder() {
        String gradle = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir");
        Context app = instrumentation.getTargetContext();
        File folder = gradle != null ? new File(gradle) : app.getExternalMediaDirs()[0];
        if (folder == null) folder = app.getCacheDir(); // No shared storage.
        folder.mkdirs();
        return folder;
    }

    /** The last lines of a text. */
    private static String end(String text, int lines, int chars) {
        if (text.isEmpty()) return text;
        int start = text.length();
        while (start > 0 && lines-- > 0) start = text.lastIndexOf('\n', start - 1);
        return text.substring(Math.max(start + 1, text.length() - chars));
    }

    /** One control character would make the XML report unreadable, and CI would print nothing. */
    private static String printable(String text) {
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints().forEach(c -> out.appendCodePoint(
                c == '\n' || c == '\t' || (c >= ' ' && c < 0x7f) || (c > 0x9f && c < 0xd800) || (c > 0xdfff && c < 0xfffe)
                        || c > 0xffff ? c : '?'));
        return out.toString();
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
