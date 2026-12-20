package dev.surfloader.bootstrap;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.ref.WeakReference;

/**
 * In-game mods panel and activity tracking.
 *
 * <p>The visible MODS button is a real Unity UI button cloned from one of the
 * game's own bottom-bar buttons by the native loader, so it only exists on the
 * game's home screen and uses the game's own artwork and font. This class only
 * keeps track of the current Android activity and shows the dark mod-list
 * dialog when that native button is tapped. All failures are swallowed and
 * logged so the panel can never crash the game.</p>
 */
public final class ModsOverlay {
    private static final String TAG = "SurfLoader";

    private static final int COLOR_INK = Color.parseColor("#2A1500");
    private static final int COLOR_YELLOW = Color.parseColor("#FFD21F");
    private static final int COLOR_ORANGE = Color.parseColor("#FF8A00");
    private static final int COLOR_PANEL_TOP = Color.parseColor("#241A10");
    private static final int COLOR_PANEL_BOTTOM = Color.parseColor("#120D08");
    private static final int COLOR_ROW = Color.parseColor("#30251A");
    private static final int COLOR_TEXT = Color.parseColor("#FFF7E0");
    private static final int COLOR_MUTED = Color.parseColor("#C9B99A");
    private static final int COLOR_LOADED = Color.parseColor("#7CFF6B");
    private static final int COLOR_FAILED = Color.parseColor("#FFB34D");

    private static boolean sInstalled;
    private static WeakReference<Activity> sCurrentActivity;
    private static Handler sMainHandler;
    private static Dialog sDialog;

    private static native String[] nativeListMods();

    private ModsOverlay() {
    }

    /** Called from JNI once the loader has started. Safe from any thread. */
    public static void install(final Context context) {
        if (context == null) {
            return;
        }
        try {
            final Context appContext = context.getApplicationContext();
            if (!(appContext instanceof Application)) {
                Log.w(TAG, "ModsOverlay: application context is unavailable");
                return;
            }
            final Application app = (Application) appContext;
            if (Looper.myLooper() == Looper.getMainLooper()) {
                installOnMain(app);
            } else {
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        installOnMain(app);
                    }
                });
            }
        } catch (Throwable t) {
            Log.w(TAG, "ModsOverlay: install failed", t);
        }
    }

    private static void installOnMain(Application app) {
        if (sInstalled) {
            return;
        }
        sInstalled = true;
        sMainHandler = new Handler(Looper.getMainLooper());
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(Activity activity) {
            }

            @Override
            public void onActivityResumed(Activity activity) {
                sCurrentActivity = new WeakReference<>(activity);
            }

            @Override
            public void onActivityPaused(Activity activity) {
            }

            @Override
            public void onActivityStopped(Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
                if (sCurrentActivity != null && sCurrentActivity.get() == activity) {
                    sCurrentActivity = null;
                }
            }
        });
        Log.i(TAG, "ModsOverlay: tracking game activity for the native MODS button");
    }

    /**
     * Called from JNI when the in-game Unity MODS button is tapped. Can be
     * invoked from any thread; the dialog is always created on the main thread.
     */
    public static void showPanel() {
        try {
            Handler handler = sMainHandler;
            if (handler == null) {
                handler = new Handler(Looper.getMainLooper());
                sMainHandler = handler;
            }
            handler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Activity activity = sCurrentActivity != null ? sCurrentActivity.get() : null;
                        if (activity == null) {
                            Log.w(TAG, "ModsOverlay: no resumed activity for mods panel");
                            return;
                        }
                        showPanel(activity);
                    } catch (Throwable t) {
                        Log.w(TAG, "ModsOverlay: could not open mods panel", t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "ModsOverlay: showPanel failed", t);
        }
    }

    private static void showPanel(final Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        if (sDialog != null && sDialog.isShowing()) {
            return;
        }

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setContentView(buildPanel(activity, dialog));
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface d) {
                if (sDialog == dialog) {
                    sDialog = null;
                }
            }
        });

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.dimAmount = 0.72f;
            window.setAttributes(attrs);
        }
        sDialog = dialog;
        dialog.show();
        if (window != null) {
            int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
            int width = Math.min(dp(activity, 400), screenWidth - dp(activity, 40));
            if (width < dp(activity, 240)) {
                width = screenWidth - dp(activity, 16);
            }
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
    }

    private static View buildPanel(final Context context, final Dialog dialog) {
        final LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(context, 18), dp(context, 16), dp(context, 18), dp(context, 16));
        GradientDrawable background = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{COLOR_PANEL_TOP, COLOR_PANEL_BOTTOM});
        background.setCornerRadius(dp(context, 20));
        background.setStroke(dp(context, 2), COLOR_YELLOW);
        root.setBackground(background);

        // Header
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(context);
        title.setText("MODS");
        title.setTextColor(COLOR_YELLOW);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        title.setLetterSpacing(0.10f);
        title.setShadowLayer(dp(context, 2), dp(context, 2), dp(context, 2), 0xCC000000);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(title, titleLp);

        TextView brand = new TextView(context);
        brand.setText("SURFLOADER");
        brand.setTextColor(COLOR_MUTED);
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setLetterSpacing(0.18f);
        header.addView(brand);

        View divider = new View(context);
        divider.setBackgroundColor(0x55FFD21F);
        LinearLayout.LayoutParams dividerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1));
        dividerLp.topMargin = dp(context, 10);
        dividerLp.bottomMargin = dp(context, 12);
        root.addView(divider, dividerLp);

        // Scrollable mod list
        ScrollView scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        int screenHeight = context.getResources().getDisplayMetrics().heightPixels;
        int listHeight = Math.min(dp(context, 250), screenHeight - dp(context, 220));
        if (listHeight < dp(context, 110)) {
            listHeight = dp(context, 110);
        }
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, listHeight);
        root.addView(scroll, scrollLp);

        LinearLayout list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        String[] mods = null;
        try {
            mods = nativeListMods();
        } catch (Throwable t) {
            Log.w(TAG, "ModsOverlay: nativeListMods failed", t);
        }
        if (mods == null || mods.length == 0) {
            TextView empty = new TextView(context);
            empty.setText("No mods loaded.\nImport a mod in SurfLoader Manager, then rebuild the patched game.");
            empty.setTextColor(COLOR_MUTED);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            empty.setGravity(Gravity.CENTER);
            empty.setLineSpacing(dp(context, 3), 1f);
            list.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            for (String mod : mods) {
                if (mod == null) {
                    continue;
                }
                String[] fields = mod.split("\n", -1);
                String name = fields.length > 0 && fields[0].length() > 0 ? fields[0] : "Unnamed mod";
                String version = fields.length > 1 ? fields[1] : "?";
                String author = fields.length > 2 ? fields[2] : "?";
                boolean loaded = fields.length > 3 && "1".equals(fields[3]);
                list.addView(buildRow(context, name, version, author, loaded));
            }
        }

        // Footer
        LinearLayout footer = new LinearLayout(context);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = dp(context, 12);
        root.addView(footer, footerLp);

        TextView hint = new TextView(context);
        hint.setText(mods != null ? mods.length + " mod(s) loaded" : "SurfLoader");
        hint.setTextColor(COLOR_MUTED);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        footer.addView(hint, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView close = new TextView(context);
        close.setText("CLOSE");
        close.setTextColor(COLOR_INK);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        close.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        close.setLetterSpacing(0.08f);
        close.setGravity(Gravity.CENTER);
        close.setPadding(dp(context, 22), dp(context, 10), dp(context, 22), dp(context, 10));
        GradientDrawable closeBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{COLOR_YELLOW, COLOR_ORANGE});
        closeBg.setCornerRadius(dp(context, 12));
        closeBg.setStroke(dp(context, 2), COLOR_INK);
        close.setBackground(closeBg);
        close.setClickable(true);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        footer.addView(close);

        return root;
    }

    private static View buildRow(Context context, String name, String version, String author, boolean loaded) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_ROW);
        bg.setCornerRadius(dp(context, 12));
        bg.setStroke(dp(context, 1), 0x55FFD21F);
        row.setBackground(bg);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(context, 8);
        row.setLayoutParams(rowLp);

        TextView nameView = new TextView(context);
        nameView.setText(name);
        nameView.setTextColor(COLOR_TEXT);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        nameView.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(nameView);

        TextView meta = new TextView(context);
        meta.setText("v" + version + "  \u2022  " + author);
        meta.setTextColor(COLOR_MUTED);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = dp(context, 2);
        row.addView(meta, metaLp);

        TextView status = new TextView(context);
        status.setText(loaded ? "LOADED" : "INIT FAILED");
        status.setTextColor(loaded ? COLOR_LOADED : COLOR_FAILED);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        status.setTypeface(Typeface.DEFAULT_BOLD);
        status.setLetterSpacing(0.10f);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(context, 4);
        row.addView(status, statusLp);
        return row;
    }

    private static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }
}
