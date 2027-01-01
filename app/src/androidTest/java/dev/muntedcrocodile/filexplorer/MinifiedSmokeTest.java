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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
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
        activity = instrumentation.startActivitySync(launch);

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
        click("Close"); // The search screen's.
        click("Terminal");
        // Only the running fish reports cwd on the PTY side channel.
        await(folder.getCanonicalPath(), true);
    }

    /**
     * The active window, or null. On a slow emulator another app, such as the launcher, can hang and cover
     * this one with a dialog. That one is answered. If the dialog is about this app, the test fails.
     */
    private AccessibilityNodeInfo screen() {
        AccessibilityNodeInfo root = ui.getRootInActiveWindow();
        if (root == null || !"android".contentEquals(String.valueOf(root.getPackageName()))) return root;
        AccessibilityNodeInfo button = find(root, "Wait", true, true);
        if (button == null) button = find(root, "Close app", true, true);
        if (button == null) return root;
        Context app = instrumentation.getTargetContext();
        String name = app.getApplicationInfo().loadLabel(app.getPackageManager()).toString();
        if (find(root, name, false, false) != null) throw new AssertionError(name + " hangs or has crashed");
        button.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        return null;
    }

    private void click(String label) {
        // A label can also be plain text elsewhere, such as the search screen's title.
        AccessibilityNodeInfo node = await(label, true, true);
        assertTrue("Could not click " + label, node.performAction(AccessibilityNodeInfo.ACTION_CLICK));
    }

    /** Fills the text field with this label, scrolling to it first, and waits until it shows the text. */
    private void type(String label, String text) {
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        do {
            AccessibilityNodeInfo root = screen();
            AccessibilityNodeInfo field = root == null ? null : find(root, label, true, false);
            while (field != null && !field.isEditable()) field = field.getParent();
            if (field != null) {
                Bundle value = new Bundle();
                value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                assertTrue("Could not type into " + label, field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value));
                AccessibilityNodeInfo typed = field;
                awaitChange(typed, () -> text.contentEquals(String.valueOf(typed.getText())), text + " in field " + label);
                return;
            }
            AccessibilityNodeInfo list = root == null ? null : scrollable(root);
            if (list != null) list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw timedOut("field " + label);
    }

    /** Selects the radio button in front of this label, and waits until it shows as selected. */
    private void choose(String label) {
        await(label, true);
        AccessibilityNodeInfo[] last = new AccessibilityNodeInfo[1];
        AccessibilityNodeInfo root = screen();
        assertTrue("No radio button for " + label, root != null && radioBefore(root, label, last) && last[0] != null);
        assertTrue("Could not choose " + label, last[0].performAction(AccessibilityNodeInfo.ACTION_CLICK));
        awaitChange(last[0], last[0]::isChecked, label + " to be selected");
    }

    /**
     * Waits until a control shows what was just done to it. Until the page is drawn again, its buttons
     * still use what it showed before, so a search started too early looks for the old name.
     */
    private void awaitChange(AccessibilityNodeInfo node, BooleanSupplier shown, String what) {
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        do {
            if (node.refresh() && shown.getAsBoolean()) return;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw timedOut(what);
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
            AccessibilityNodeInfo root = screen();
            if (root != null) {
                AccessibilityNodeInfo match = find(root, label, exact, clickable);
                if (match != null) return match;
            }
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw timedOut(label);
    }

    /**
     * Records what a timed-out wait was looking at: the screen, the terminal, the app's log and the
     * main thread. The message has the text, because CI prints it. The files also have a picture
     * and more of the log. On a real phone, the text has nothing of other apps but the package names
     * of their windows. The picture can show the status bar, a notification and the keyboard.
     */
    private AssertionError timedOut(String label) {
        String title = "Timed out waiting for " + label;
        try {
            // Room for everything, so that later steps need little memory.
            StringBuilder out = new StringBuilder(64_000).append(title);
            attempt("read the screen", out, () -> screen(out));
            // Instrumentation runs in the app's process.
            StackTraceElement[] stack = Looper.getMainLooper().getThread().getStackTrace();
            String name = "smoke-" + System.currentTimeMillis();
            attempt("take a picture", out, () -> picture(name + ".png", out));
            attempt("read the terminal", out, () -> terminal(out));
            String[] log = {""};
            attempt("read the log", out, () -> log[0] = log());
            attempt("save the report", out, () -> {
                File file = new File(outputFolder(), name + ".txt");
                String text = printable(out + mainThread(stack, stack.length) + "\nApp log:\n" + log[0]);
                Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
                out.append("\nSaved ").append(file);
            });
            // CI prints the first 400 lines, so the long stack comes last.
            attempt("add the log", out, () -> out.append("\nEnd of the app log:\n").append(end(log[0], 200, 24_000)));
            out.append(mainThread(stack, 100));
            return new AssertionError(printable(out.toString()));
        } catch (Throwable e) {
            return new AssertionError(title, e);
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    /** Runs one step. It may fail in any way, even for lack of memory, without losing the rest of the report. */
    private static void attempt(String what, StringBuilder out, Step step) {
        try {
            step.run();
        } catch (Throwable e) {
            out.append("\nCould not ").append(what).append(": ").append(e);
        }
    }

    private static String mainThread(StackTraceElement[] stack, int frames) {
        StringBuilder out = new StringBuilder("\nMain thread:");
        for (int i = 0; i < Math.min(frames, stack.length); i++) out.append("\n    ").append(stack[i]);
        return out.toString();
    }

    /**
     * Adds the active window and every window on screen, which tells a system dialog on top from a
     * screen that never loaded.
     */
    private void screen(StringBuilder out) {
        AccessibilityNodeInfo root = ui.getRootInActiveWindow();
        out.append("\nActive window: ");
        describe(root, out);
        // Listing windows needs a flag. Set only now, so passing runs behave as before.
        AccessibilityServiceInfo info = ui.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        ui.setServiceInfo(info);
        SystemClock.sleep(1_000);
        for (AccessibilityWindowInfo window : ui.getWindows()) {
            out.append("\nWindow type ").append(window.getType())
                    .append(window.isActive() ? " active" : "").append(window.isFocused() ? " focused" : "").append(": ");
            describe(window.getRoot(), out);
        }
    }

    /** Adds the package and, only for the app and system dialogs, the text. */
    private void describe(AccessibilityNodeInfo root, StringBuilder out) {
        if (root == null) {
            out.append("no content");
            return;
        }
        out.append(root.getPackageName());
        if (ours(root)) texts(root, out);
    }

    /** Whether a window belongs to the app or is a system dialog. */
    private boolean ours(AccessibilityNodeInfo root) {
        if (root == null) return false;
        String name = String.valueOf(root.getPackageName());
        return name.equals(instrumentation.getTargetContext().getPackageName()) || name.equals("android");
    }

    /** Whether no other app is in front. The status bar, a notification and the keyboard don't count. */
    private boolean oursInFront() {
        if (!ours(ui.getRootInActiveWindow())) return false;
        for (AccessibilityWindowInfo window : ui.getWindows()) {
            // The active window also covers a status bar that is pulled down.
            if ((window.isActive() || window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION)
                    && !ours(window.getRoot())) return false;
        }
        return true;
    }

    /** Adds the terminal's text, which accessibility does not see. The main thread owns it and may be stuck. */
    private void terminal(StringBuilder out) throws Exception {
        FutureTask<String> read = new FutureTask<>(() -> terminalText(activity.getWindow().getDecorView()));
        new Handler(Looper.getMainLooper()).post(read);
        String text = read.get(5, TimeUnit.SECONDS);
        if (text == null) out.append("\nNo terminal view found.");
        else out.append("\nTerminal:\n").append(end(text, 60, 6_000));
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

    private void picture(String name, StringBuilder out) throws IOException {
        // The emulator holds nothing private.
        if (!Build.HARDWARE.equals("ranchu") && !oursInFront()) {
            out.append("\nNo picture, because another app may be in front.");
            return;
        }
        Bitmap picture = ui.takeScreenshot();
        if (picture == null) {
            out.append("\nThe system took no picture.");
            return;
        }
        File file = new File(outputFolder(), name);
        try (OutputStream to = Files.newOutputStream(file.toPath())) {
            picture.compress(Bitmap.CompressFormat.PNG, 100, to);
        }
        out.append("\nSaved ").append(file);
    }

    /** The app's own log. Android gives an app no other lines. */
    private String log() throws IOException, InterruptedException {
        File file = new File(instrumentation.getTargetContext().getCacheDir(), "smoke-log.txt");
        Process logcat = new ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "3000")
                .redirectErrorStream(true).redirectOutput(file).start();
        boolean done = logcat.waitFor(10, TimeUnit.SECONDS);
        if (!done) logcat.destroyForcibly();
        String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        return done ? text : text + "\nlogcat did not finish";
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
