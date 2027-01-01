// SPDX-License-Identifier: AGPL-3.0-or-later
package android.widget;

import android.content.Context;

/** The one of android.jar returns null on the host JVM. This one remembers what it was told to show. */
public class Toast {
    public static final int LENGTH_SHORT = 0;
    public static final int LENGTH_LONG = 1;
    public static volatile String shown;

    private final String text;

    private Toast(String text) { this.text = text; }

    public static Toast makeText(Context context, CharSequence text, int duration) { return new Toast(text.toString()); }

    public void show() { shown = text; }
}
