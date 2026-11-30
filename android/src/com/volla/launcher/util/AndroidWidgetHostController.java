package com.volla.launcher.util;

import android.app.Activity;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidnative.SystemDispatcher;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class AndroidWidgetHostController {
    private static final String TAG = "AndroidWidgetHost";
    private static final int HOST_ID = 0x564f4c4c;
    private static final int REQUEST_PICK_WIDGET = 9319;
    private static final int REQUEST_CONFIGURE_WIDGET = 9322;
    private static final int GRID_SIZE_DP = 16;
    private static final String PREFERENCES = "android_widget_host";
    private static final String WIDGET_ORDER = "widget_order";
    private static final String WIDGET_LAYOUT_PREFIX = "widget_layout_";

    private final Activity activity;
    private final AppWidgetManager appWidgetManager;
    private final AppWidgetHost appWidgetHost;
    private final SharedPreferences preferences;
    private final Map<Integer, AppWidgetHostView> hostedViews = new HashMap<>();
    private final Map<Integer, WidgetFrame> widgetFrames = new HashMap<>();
    private final Map<Integer, FrameLayout.LayoutParams> pendingLayouts = new HashMap<>();
    private final Map<Integer, WidgetBounds> layoutBounds = new HashMap<>();
    private final Map<Integer, RectF> builtInWidgetBounds = new HashMap<>();
    private final Set<Integer> visibleWidgetIds = new HashSet<>();
    private final SystemDispatcher.Listener dispatcherListener;

    private ViewGroup overlayRoot;
    private FrameLayout overlay;
    private int pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
    private boolean listening;
    private boolean editMode;
    private float pageOffsetDp;
    private String activeLayoutMode = "expanded";

    public AndroidWidgetHostController(Activity activity) {
        this.activity = activity;
        appWidgetManager = AppWidgetManager.getInstance(activity);
        preferences = activity.getSharedPreferences(PREFERENCES, Activity.MODE_PRIVATE);
        appWidgetHost = new AppWidgetHost(activity, HOST_ID);
        dispatcherListener = (type, message) -> {
            if (message == null) return;
            if ("volla.launcher.androidWidget.add".equals(type)) {
                runOnUiThread(this::launchPublicWidgetPicker);
            } else if ("volla.launcher.androidWidget.remove".equals(type)) {
                runOnUiThread(() -> removeWidget(getInt(message, "id", -1)));
            } else if ("volla.launcher.androidWidget.list".equals(type)) {
                runOnUiThread(() -> dispatchWidgetList(
                        getString(message, "layoutMode", activeLayoutMode)));
            } else if ("volla.launcher.androidWidget.layout".equals(type)) {
                runOnUiThread(() -> updateWidgetLayout(message));
            } else if ("volla.launcher.androidWidget.editMode".equals(type)) {
                runOnUiThread(() -> setEditMode(Boolean.TRUE.equals(message.get("enabled"))));
            } else if ("volla.launcher.androidWidget.builtInBounds".equals(type)) {
                runOnUiThread(() -> updateBuiltInWidgetBounds(message));
            } else if ("volla.launcher.androidWidget.pageOffset".equals(type)) {
                runOnUiThread(() -> setPageOffset(getFloat(message, "x", 0f)));
            }
        };
        SystemDispatcher.addListener(dispatcherListener);
        runOnUiThread(this::attachOverlay);
    }

    public void onResume() {
        runOnUiThread(() -> {
            attachOverlay();
            if (!listening) {
                appWidgetHost.startListening();
                listening = true;
            }
            dispatchWidgetList(activeLayoutMode);
        });
    }

    public void onPause() {
        runOnUiThread(() -> {
            setEditMode(false);
            if (listening) {
                appWidgetHost.stopListening();
                listening = false;
            }
        });
    }

    public void onDestroy() {
        onPause();
        SystemDispatcher.removeListener(dispatcherListener);
        if (overlay != null && overlay.getParent() instanceof ViewGroup) {
            ((ViewGroup) overlay.getParent()).removeView(overlay);
        }
        hostedViews.clear();
        widgetFrames.clear();
        layoutBounds.clear();
        builtInWidgetBounds.clear();
    }

    public boolean onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_PICK_WIDGET) {
            if (resultCode != Activity.RESULT_OK || data == null) {
                discardPendingWidget();
                return true;
            }
            int selectedWidgetId = data.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,
                    pendingWidgetId);
            if (selectedWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
                discardPendingWidget();
                dispatchError("The selected widget could not be added");
                return true;
            }
            if (pendingWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID &&
                    selectedWidgetId != pendingWidgetId) {
                appWidgetHost.deleteAppWidgetId(pendingWidgetId);
            }
            pendingWidgetId = selectedWidgetId;
            configureOrAddWidget(pendingWidgetId);
            return true;
        }
        if (requestCode == REQUEST_CONFIGURE_WIDGET) {
            if (resultCode == Activity.RESULT_OK) {
                finishAddingWidget(pendingWidgetId);
            } else {
                discardPendingWidget();
            }
            return true;
        }
        return false;
    }

    private void runOnUiThread(Runnable action) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(action);
    }

    private void attachOverlay() {
        View root = activity.getWindow().getDecorView();
        if (!(root instanceof ViewGroup)) {
            Log.e(TAG, "Activity decor root is not a ViewGroup; Android widgets cannot be attached");
            return;
        }
        overlayRoot = (ViewGroup) root;
        if (overlay == null) {
            overlay = new WidgetOverlay();
            overlay.setClipChildren(true);
            overlay.setClipToPadding(true);
            overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        }
        if (overlay.getParent() != overlayRoot) {
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
            overlayRoot.addView(overlay, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        overlay.bringToFront();
        for (Integer widgetId : new ArrayList<>(widgetFrames.keySet())) {
            WidgetFrame frame = widgetFrames.get(widgetId);
            if (frame != null && frame.getParent() != overlay) {
                overlay.addView(frame, layoutFor(widgetId));
            }
        }
    }

    private void launchPublicWidgetPicker() {
        if (pendingWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            Log.w(TAG, "Ignoring widget picker request while another widget is being configured");
            return;
        }
        try {
            pendingWidgetId = appWidgetHost.allocateAppWidgetId();
            Intent pickerIntent = new Intent(AppWidgetManager.ACTION_APPWIDGET_PICK);
            pickerIntent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, pendingWidgetId);
            activity.startActivityForResult(pickerIntent, REQUEST_PICK_WIDGET);
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to launch the public Android widget picker", error);
            discardPendingWidget();
            dispatchError("Unable to open Android widget picker");
        }
    }

    private void configureOrAddWidget(int widgetId) {
        AppWidgetProviderInfo provider = appWidgetManager.getAppWidgetInfo(widgetId);
        if (provider == null) {
            Log.e(TAG, "Selected widget is not bound: " + widgetId);
            discardPendingWidget();
            dispatchError("The selected widget could not be added");
            return;
        }
        if (provider.configure != null) {
            try {
                appWidgetHost.startAppWidgetConfigureActivityForResult(
                        activity, widgetId, 0, REQUEST_CONFIGURE_WIDGET, null);
            } catch (RuntimeException error) {
                Log.e(TAG, "Unable to launch widget configuration", error);
                discardPendingWidget();
                dispatchError("Unable to configure the selected widget");
            }
        } else {
            finishAddingWidget(widgetId);
        }
    }

    private void finishAddingWidget(int widgetId) {
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID ||
                appWidgetManager.getAppWidgetInfo(widgetId) == null) {
            discardPendingWidget();
            return;
        }
        List<Integer> order = readWidgetOrder();
        if (!order.contains(widgetId)) order.add(widgetId);
        writeWidgetOrder(order);
        pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
        ensureWidgetView(widgetId);
        dispatchWidgetList(activeLayoutMode);
    }

    private void discardPendingWidget() {
        if (pendingWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            appWidgetHost.deleteAppWidgetId(pendingWidgetId);
            pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
        }
    }

    private void removeWidget(int widgetId) {
        AppWidgetHostView view = hostedViews.remove(widgetId);
        WidgetFrame frame = widgetFrames.remove(widgetId);
        View viewToRemove = frame != null ? frame : view;
        if (viewToRemove != null && viewToRemove.getParent() instanceof ViewGroup) {
            ((ViewGroup) viewToRemove.getParent()).removeView(viewToRemove);
        }
        pendingLayouts.remove(widgetId);
        layoutBounds.remove(widgetId);
        visibleWidgetIds.remove(widgetId);
        SharedPreferences.Editor editor = preferences.edit();
        for (String mode : new String[] {"compact", "expanded"}) {
            editor.remove(layoutPreferenceKey(widgetId, "x", mode))
                    .remove(layoutPreferenceKey(widgetId, "y", mode))
                    .remove(layoutPreferenceKey(widgetId, "width", mode))
                    .remove(layoutPreferenceKey(widgetId, "height", mode));
        }
        editor.remove(legacyLayoutPreferenceKey(widgetId, "x"))
                .remove(legacyLayoutPreferenceKey(widgetId, "y"))
                .remove(legacyLayoutPreferenceKey(widgetId, "width"))
                .remove(legacyLayoutPreferenceKey(widgetId, "height"))
                .apply();
        appWidgetHost.deleteAppWidgetId(widgetId);
        List<Integer> order = readWidgetOrder();
        order.remove(Integer.valueOf(widgetId));
        writeWidgetOrder(order);
        dispatchWidgetList(activeLayoutMode);
    }

    private void ensureWidgetView(int widgetId) {
        AppWidgetProviderInfo provider = appWidgetManager.getAppWidgetInfo(widgetId);
        if (provider == null) return;
        AppWidgetHostView view = hostedViews.get(widgetId);
        if (view == null) {
            view = appWidgetHost.createView(activity, widgetId, provider);
            view.setFocusable(true);
            hostedViews.put(widgetId, view);
            WidgetFrame frame = new WidgetFrame(widgetId, view, provider);
            widgetFrames.put(widgetId, frame);
            if (overlay != null) overlay.addView(frame, layoutFor(widgetId));
        }
        FrameLayout.LayoutParams params = layoutFor(widgetId);
        WidgetFrame frame = widgetFrames.get(widgetId);
        if (frame != null) {
            frame.setLayoutParams(params);
            frame.setEditMode(editMode);
            frame.setTranslationX(dpToPixels(pageOffsetDp));
            frame.setWidgetVisible(visibleWidgetIds.contains(widgetId));
        }
    }

    private void setPageOffset(float offsetDp) {
        pageOffsetDp = offsetDp;
        float offsetPixels = dpToPixels(offsetDp);
        for (WidgetFrame frame : widgetFrames.values()) {
            frame.setTranslationX(offsetPixels);
        }
    }

    private void updateBuiltInWidgetBounds(Map message) {
        int widgetId = getInt(message, "id", -1);
        if (widgetId < 0) return;
        if (!Boolean.TRUE.equals(message.get("visible"))) {
            builtInWidgetBounds.remove(widgetId);
            return;
        }
        float left = dpToPixels(getInt(message, "x", 0));
        float top = dpToPixels(getInt(message, "y", 0));
        float right = left + dpToPixels(getInt(message, "width", 0));
        float bottom = top + dpToPixels(getInt(message, "height", 0));
        builtInWidgetBounds.put(widgetId, new RectF(left, top, right, bottom));
    }

    private void updateWidgetLayout(Map message) {
        int widgetId = getInt(message, "id", -1);
        if (widgetId < 0) return;
        AppWidgetProviderInfo provider = appWidgetManager.getAppWidgetInfo(widgetId);
        if (provider == null) return;
        if (overlayRoot == null || overlayRoot.getWidth() == 0 || overlayRoot.getHeight() == 0) {
            if (overlay != null) {
                Map pendingMessage = new HashMap(message);
                overlay.post(() -> updateWidgetLayout(pendingMessage));
            }
            return;
        }
        String layoutMode = getString(message, "layoutMode", activeLayoutMode);
        if (!"compact".equals(layoutMode) && !"expanded".equals(layoutMode)) {
            layoutMode = "expanded";
        }
        activeLayoutMode = layoutMode;
        WidgetBounds bounds = new WidgetBounds(
                clamp(getInt(message, "minX", 0), 0, maxDimensionDp(true)),
                clamp(getInt(message, "minY", 0), 0, maxDimensionDp(false)),
                clamp(getInt(message, "maxX", maxDimensionDp(true)), 0,
                        maxDimensionDp(true)),
                clamp(getInt(message, "maxY", maxDimensionDp(false)), 0,
                        maxDimensionDp(false)), layoutMode);
        bounds.right = Math.max(bounds.left, bounds.right);
        bounds.bottom = Math.max(bounds.top, bounds.bottom);
        layoutBounds.put(widgetId, bounds);
        int width = Math.max(1, getInt(message, "width", provider.minWidth));
        int height = Math.max(1, getInt(message, "height", provider.minHeight));
        width = Math.min(width, Math.max(1, bounds.right - bounds.left));
        height = Math.min(height, Math.max(1, bounds.bottom - bounds.top));
        int x = clamp(getInt(message, "x", bounds.left), bounds.left,
                Math.max(bounds.left, bounds.right - width));
        int y = clamp(getInt(message, "y", bounds.top), bounds.top,
                Math.max(bounds.top, bounds.bottom - height));
        boolean layoutWasClamped = x != getInt(message, "x", 0) ||
                y != getInt(message, "y", 0) ||
                width != getInt(message, "width", provider.minWidth) ||
                height != getInt(message, "height", provider.minHeight);
        boolean visible = Boolean.TRUE.equals(message.get("visible"));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                dpToPixels(width), dpToPixels(height), Gravity.TOP | Gravity.LEFT);
        params.leftMargin = dpToPixels(x);
        params.topMargin = dpToPixels(y);
        pendingLayouts.put(widgetId, params);
        if (visible) visibleWidgetIds.add(widgetId);
        else visibleWidgetIds.remove(widgetId);
        ensureWidgetView(widgetId);
        updateWidgetSize(widgetId, width, height);
        saveWidgetLayout(widgetId, x, y, width, height, layoutMode);
        if (layoutWasClamped) {
            dispatchWidgetGeometry(widgetId, x, y, width, height);
        }
    }

    private void updateWidgetSize(int widgetId, int widthDp, int heightDp) {
        Bundle options = appWidgetManager.getAppWidgetOptions(widgetId);
        if (options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) == widthDp &&
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH) == widthDp &&
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) == heightDp &&
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT) == heightDp) {
            return;
        }
        options.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, widthDp);
        options.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, widthDp);
        options.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, heightDp);
        options.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, heightDp);
        appWidgetManager.updateAppWidgetOptions(widgetId, options);
    }

    private FrameLayout.LayoutParams layoutFor(int widgetId) {
        FrameLayout.LayoutParams params = pendingLayouts.get(widgetId);
        if (params != null) return params;
        AppWidgetProviderInfo provider = appWidgetManager.getAppWidgetInfo(widgetId);
        WidgetBounds storedBounds = boundsFor(widgetId);
        int screenWidth = maxDimensionDp(true);
        int screenHeight = maxDimensionDp(false);
        int left = clamp(storedBounds.left, 0, screenWidth);
        int top = clamp(storedBounds.top, 0, screenHeight);
        int right = clamp(storedBounds.right, left, screenWidth);
        int bottom = clamp(storedBounds.bottom, top, screenHeight);
        int width = clamp(getSavedDimension(widgetId, "width",
                provider != null ? Math.max(1, provider.minWidth) : 1, activeLayoutMode),
                1, Math.max(1, right - left));
        int height = clamp(getSavedDimension(widgetId, "height",
                provider != null ? Math.max(1, provider.minHeight) : 1, activeLayoutMode),
                1, Math.max(1, bottom - top));
        int x = clamp(getSavedDimension(widgetId, "x", left, activeLayoutMode), left,
                Math.max(left, right - width));
        int y = clamp(getSavedDimension(widgetId, "y", top, activeLayoutMode), top,
                Math.max(top, bottom - height));
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(
                dpToPixels(width), dpToPixels(height), Gravity.TOP | Gravity.LEFT);
        layout.leftMargin = dpToPixels(x);
        layout.topMargin = dpToPixels(y);
        return layout;
    }

    private void dispatchWidgetList(String layoutMode) {
        activeLayoutMode = "compact".equals(layoutMode) ? "compact" : "expanded";
        List<Integer> widgetIds = readWidgetOrder();
        int[] hostWidgetIds = appWidgetHost.getAppWidgetIds();
        Set<Integer> hostedIds = new HashSet<>();
        for (int id : hostWidgetIds) hostedIds.add(id);
        for (int id : hostWidgetIds) {
            if (!widgetIds.contains(id)) widgetIds.add(id);
        }
        widgetIds.removeIf(id -> !hostedIds.contains(id));
        writeWidgetOrder(widgetIds);

        List<Map<String, Object>> widgets = new ArrayList<>();
        for (Integer widgetId : widgetIds) {
            AppWidgetProviderInfo provider = appWidgetManager.getAppWidgetInfo(widgetId);
            if (provider == null) continue;
            ensureWidgetView(widgetId);
            Map<String, Object> widget = new HashMap<>();
            widget.put("id", widgetId);
            widget.put("label", provider.loadLabel(activity.getPackageManager()));
            widget.put("packageName", provider.provider.getPackageName());
            widget.put("minWidth", Math.max(1, provider.minWidth));
            widget.put("minHeight", Math.max(1, provider.minHeight));
            widget.put("minResizeWidth", Math.max(1, provider.minResizeWidth > 0
                    ? provider.minResizeWidth : provider.minWidth));
            widget.put("minResizeHeight", Math.max(1, provider.minResizeHeight > 0
                    ? provider.minResizeHeight : provider.minHeight));
            widget.put("resizeMode", provider.resizeMode);
            widget.put("layoutMode", activeLayoutMode);
            widget.put("hasSavedLayout", hasSavedLayout(widgetId, activeLayoutMode));
            widget.put("x", getSavedDimension(widgetId, "x", 0, activeLayoutMode));
            widget.put("y", getSavedDimension(widgetId, "y", 0, activeLayoutMode));
            widget.put("width", getSavedDimension(widgetId, "width", 0, activeLayoutMode));
            widget.put("height", getSavedDimension(widgetId, "height", 0, activeLayoutMode));
            widgets.add(widget);
        }
        Map<String, Object> response = new HashMap<>();
        response.put("widgets", widgets);
        SystemDispatcher.dispatch("volla.launcher.androidWidgetsChanged", response);
    }

    private void dispatchError(String message) {
        Map<String, Object> response = new HashMap<>();
        response.put("message", message);
        SystemDispatcher.dispatch("volla.launcher.androidWidgetError", response);
    }

    private List<Integer> readWidgetOrder() {
        String encoded = preferences.getString(WIDGET_ORDER, "");
        List<Integer> order = new ArrayList<>();
        if (encoded == null || encoded.isEmpty()) return order;
        for (String value : encoded.split(",")) {
            try {
                order.add(Integer.parseInt(value));
            } catch (NumberFormatException error) {
                Log.w(TAG, "Ignoring invalid persisted widget ID: " + value);
            }
        }
        return order;
    }

    private void writeWidgetOrder(List<Integer> order) {
        StringBuilder encoded = new StringBuilder();
        for (Integer id : order) {
            if (encoded.length() > 0) encoded.append(',');
            encoded.append(id);
        }
        preferences.edit().putString(WIDGET_ORDER, encoded.toString()).apply();
    }

    private void setEditMode(boolean enabled) {
        if (editMode == enabled) return;
        editMode = enabled;
        for (WidgetFrame frame : widgetFrames.values()) {
            frame.setEditMode(enabled);
        }
        if (overlay != null) overlay.invalidate();
        Map<String, Object> response = new HashMap<>();
        response.put("enabled", enabled);
        SystemDispatcher.dispatch("volla.launcher.androidWidgetEditModeChanged", response);
    }

    private void saveWidgetLayout(int widgetId, int x, int y, int width, int height,
                                  String layoutMode) {
        SharedPreferences.Editor editor = preferences.edit()
                .putInt(layoutPreferenceKey(widgetId, "x", layoutMode), x)
                .putInt(layoutPreferenceKey(widgetId, "y", layoutMode), y)
                .putInt(layoutPreferenceKey(widgetId, "width", layoutMode), width)
                .putInt(layoutPreferenceKey(widgetId, "height", layoutMode), height);
        if ("expanded".equals(layoutMode)) {
            editor.putInt(legacyLayoutPreferenceKey(widgetId, "x"), x)
                    .putInt(legacyLayoutPreferenceKey(widgetId, "y"), y)
                    .putInt(legacyLayoutPreferenceKey(widgetId, "width"), width)
                    .putInt(legacyLayoutPreferenceKey(widgetId, "height"), height);
        }
        editor.apply();
    }

    private int getSavedDimension(int widgetId, String dimension, int fallback,
                                  String layoutMode) {
        String key = layoutPreferenceKey(widgetId, dimension, layoutMode);
        if (preferences.contains(key)) return preferences.getInt(key, fallback);
        if ("expanded".equals(layoutMode)) {
            return preferences.getInt(legacyLayoutPreferenceKey(widgetId, dimension), fallback);
        }
        return fallback;
    }

    private boolean hasSavedLayout(int widgetId, String layoutMode) {
        return hasSavedDimension(widgetId, "x", layoutMode) &&
                hasSavedDimension(widgetId, "y", layoutMode) &&
                hasSavedDimension(widgetId, "width", layoutMode) &&
                hasSavedDimension(widgetId, "height", layoutMode);
    }

    private boolean hasSavedDimension(int widgetId, String dimension, String layoutMode) {
        return preferences.contains(layoutPreferenceKey(widgetId, dimension, layoutMode)) ||
                ("expanded".equals(layoutMode) &&
                        preferences.contains(legacyLayoutPreferenceKey(widgetId, dimension)));
    }

    private String layoutPreferenceKey(int widgetId, String dimension, String layoutMode) {
        return WIDGET_LAYOUT_PREFIX + layoutMode + "_" + widgetId + "_" + dimension;
    }

    private String legacyLayoutPreferenceKey(int widgetId, String dimension) {
        return WIDGET_LAYOUT_PREFIX + widgetId + "_" + dimension;
    }

    private int maxDimensionDp(boolean horizontal) {
        int pixels = overlayRoot == null ? 0
                : horizontal ? overlayRoot.getWidth() : overlayRoot.getHeight();
        if (pixels <= 0) {
            pixels = horizontal
                    ? activity.getResources().getDisplayMetrics().widthPixels
                    : activity.getResources().getDisplayMetrics().heightPixels;
        }
        return Math.max(1, pixelsToDp(pixels));
    }

    private WidgetBounds boundsFor(int widgetId) {
        WidgetBounds bounds = layoutBounds.get(widgetId);
        if (bounds != null) return bounds;
        return new WidgetBounds(0, 0, maxDimensionDp(true), maxDimensionDp(false),
                activeLayoutMode);
    }

    private int dpToPixels(int dp) {
        return Math.round(dp * activity.getResources().getDisplayMetrics().density);
    }

    private float dpToPixels(float dp) {
        return dp * activity.getResources().getDisplayMetrics().density;
    }

    private int pixelsToDp(float pixels) {
        return Math.round(pixels / activity.getResources().getDisplayMetrics().density);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private static int getInt(Map message, String key, int fallback) {
        Object value = message.get(key);
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static String getString(Map message, String key, String fallback) {
        Object value = message.get(key);
        return value instanceof String ? (String) value : fallback;
    }

    private static float getFloat(Map message, String key, float fallback) {
        Object value = message.get(key);
        return value instanceof Number ? ((Number) value).floatValue() : fallback;
    }

    private final class WidgetFrame extends FrameLayout {
        private final int widgetId;
        private final AppWidgetHostView hostView;
        private final AppWidgetProviderInfo provider;
        private final Paint editPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean editing;
        private boolean resizing;
        private float startRawX;
        private float startRawY;
        private int startX;
        private int startY;
        private int startWidth;
        private int startHeight;
        private boolean longPressTriggered;
        private boolean childTouchCancelled;
        private final Runnable longPressRunnable = () -> {
            longPressTriggered = true;
            AndroidWidgetHostController.this.setEditMode(true);
        };

        WidgetFrame(int widgetId, AppWidgetHostView hostView, AppWidgetProviderInfo provider) {
            super(activity);
            this.widgetId = widgetId;
            this.hostView = hostView;
            this.provider = provider;
            setWillNotDraw(false);
            setVisibility(View.GONE);
            addView(hostView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            editPaint.setColor(0xffff321f);
            editPaint.setStyle(Paint.Style.STROKE);
            editPaint.setStrokeWidth(dpToPixels(2));
        }

        void setEditMode(boolean enabled) {
            editing = enabled;
            invalidate();
        }

        void setWidgetVisible(boolean visible) {
            animate().cancel();
            if (visible) {
                setAlpha(1f);
                setVisibility(View.VISIBLE);
            } else {
                setVisibility(View.GONE);
            }
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (!editing) return;
            float handleSize = dpToPixels(20);
            canvas.drawRect(1, 1, getWidth() - 1, getHeight() - 1, editPaint);
            if (provider.resizeMode != AppWidgetProviderInfo.RESIZE_NONE) {
                editPaint.setStyle(Paint.Style.FILL);
                canvas.drawRoundRect(new RectF(getWidth() - handleSize, getHeight() - handleSize,
                        getWidth(), getHeight()), dpToPixels(3), dpToPixels(3), editPaint);
                editPaint.setStyle(Paint.Style.STROKE);
            }
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (!editing) {
                if (action == MotionEvent.ACTION_DOWN) {
                    captureGestureStart(event);
                    longPressTriggered = false;
                    childTouchCancelled = false;
                    postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout());
                } else if (action == MotionEvent.ACTION_MOVE) {
                    int touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
                    if (Math.abs(event.getRawX() - startRawX) > touchSlop ||
                            Math.abs(event.getRawY() - startRawY) > touchSlop) {
                        removeCallbacks(longPressRunnable);
                    }
                } else if (action == MotionEvent.ACTION_UP ||
                        action == MotionEvent.ACTION_CANCEL) {
                    removeCallbacks(longPressRunnable);
                }
                if (!editing) return super.dispatchTouchEvent(event);
            }
            if (longPressTriggered && !childTouchCancelled) cancelChildTouch(event);
            if (action == MotionEvent.ACTION_DOWN) {
                captureGestureStart(event);
                float handleSize = dpToPixels(48);
                resizing = provider.resizeMode != AppWidgetProviderInfo.RESIZE_NONE &&
                        event.getX() >= getWidth() - handleSize &&
                        event.getY() >= getHeight() - handleSize;
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                updateFromGesture(event);
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                updateFromGesture(event);
                persistCurrentLayout();
                longPressTriggered = false;
                return true;
            }
            return true;
        }

        private void captureGestureStart(MotionEvent event) {
            startRawX = event.getRawX();
            startRawY = event.getRawY();
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) getLayoutParams();
            if (params == null) return;
            startX = pixelsToDp(params.leftMargin);
            startY = pixelsToDp(params.topMargin);
            startWidth = pixelsToDp(getWidth());
            startHeight = pixelsToDp(getHeight());
        }

        private void cancelChildTouch(MotionEvent event) {
            MotionEvent cancel = MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            super.dispatchTouchEvent(cancel);
            cancel.recycle();
            childTouchCancelled = true;
        }

        private void updateFromGesture(MotionEvent event) {
            float density = activity.getResources().getDisplayMetrics().density;
            int deltaX = Math.round((event.getRawX() - startRawX) / density);
            int deltaY = Math.round((event.getRawY() - startRawY) / density);
            int width = startWidth;
            int height = startHeight;
            int x = startX;
            int y = startY;
            if (resizing) {
                if ((provider.resizeMode & AppWidgetProviderInfo.RESIZE_HORIZONTAL) != 0) {
                    WidgetBounds bounds = boundsFor(widgetId);
                    int maxWidth = Math.max(1, bounds.right - startX);
                    int minWidth = Math.min(maxWidth, provider.minResizeWidth > 0
                            ? provider.minResizeWidth : provider.minWidth);
                    width = snapToGrid(startX + startWidth + deltaX, 0,
                            startX + minWidth, startX + maxWidth) - startX;
                }
                if ((provider.resizeMode & AppWidgetProviderInfo.RESIZE_VERTICAL) != 0) {
                    WidgetBounds bounds = boundsFor(widgetId);
                    int maxHeight = Math.max(1, bounds.bottom - startY);
                    int minHeight = Math.min(maxHeight, provider.minResizeHeight > 0
                            ? provider.minResizeHeight : provider.minHeight);
                    height = snapToGrid(startY + startHeight + deltaY, 0,
                            startY + minHeight, startY + maxHeight) - startY;
                }
            } else {
                WidgetBounds bounds = boundsFor(widgetId);
                x = snapToGrid(startX + deltaX, 0, bounds.left,
                        Math.max(bounds.left, bounds.right - width));
                y = snapToGrid(startY + deltaY, 0, bounds.top,
                        Math.max(bounds.top, bounds.bottom - height));
            }
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) getLayoutParams();
            params.width = dpToPixels(width);
            params.height = dpToPixels(height);
            params.leftMargin = dpToPixels(x);
            params.topMargin = dpToPixels(y);
            setLayoutParams(params);
        }

        private void persistCurrentLayout() {
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) getLayoutParams();
            int x = pixelsToDp(params.leftMargin);
            int y = pixelsToDp(params.topMargin);
            int width = pixelsToDp(getWidth());
            int height = pixelsToDp(getHeight());
            pendingLayouts.put(widgetId, params);
            saveWidgetLayout(widgetId, x, y, width, height,
                    boundsFor(widgetId).layoutMode);
            updateWidgetSize(widgetId, width, height);
            dispatchWidgetGeometry(widgetId, x, y, width, height);
        }
    }

    private int snapToGrid(int value, int gridOrigin, int min, int max) {
        if (max <= min) return clamp(value, min, max);
        int snapped = gridOrigin +
                Math.round((value - gridOrigin) / (float) GRID_SIZE_DP) * GRID_SIZE_DP;
        int firstGridValue = gridOrigin +
                (int) Math.ceil((min - gridOrigin) / (double) GRID_SIZE_DP) * GRID_SIZE_DP;
        int lastGridValue = gridOrigin +
                (int) Math.floor((max - gridOrigin) / (double) GRID_SIZE_DP) * GRID_SIZE_DP;
        if (firstGridValue > lastGridValue) return clamp(value, min, max);
        return clamp(snapped, firstGridValue, lastGridValue);
    }

    private final class WidgetOverlay extends FrameLayout {
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean blankTapCandidate;
        private float blankTapDownX;
        private float blankTapDownY;

        WidgetOverlay() {
            super(activity);
            setWillNotDraw(false);
            gridPaint.setColor(0x24ff321f);
            gridPaint.setStrokeWidth(Math.max(1, dpToPixels(1)));
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            if (!editMode) return super.dispatchTouchEvent(event);

            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                blankTapCandidate = !isTouchInsideWidget(event.getX(), event.getY());
                blankTapDownX = event.getX();
                blankTapDownY = event.getY();
                if (blankTapCandidate) return true;
            } else if (blankTapCandidate) {
                if (action == MotionEvent.ACTION_MOVE) {
                    int touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
                    if (Math.abs(event.getX() - blankTapDownX) > touchSlop ||
                            Math.abs(event.getY() - blankTapDownY) > touchSlop) {
                        blankTapCandidate = false;
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_UP) {
                    blankTapCandidate = false;
                    setEditMode(false);
                    return true;
                }
                if (action == MotionEvent.ACTION_CANCEL) {
                    blankTapCandidate = false;
                    return true;
                }
            }
            return super.dispatchTouchEvent(event);
        }

        private boolean isTouchInsideWidget(float x, float y) {
            for (WidgetFrame frame : widgetFrames.values()) {
                float left = frame.getLeft() + frame.getTranslationX();
                float right = frame.getRight() + frame.getTranslationX();
                if (frame.getVisibility() == View.VISIBLE && x >= left &&
                        x < right && y >= frame.getTop() && y < frame.getBottom()) {
                    return true;
                }
            }
            float pageOffsetPixels = dpToPixels(pageOffsetDp);
            for (RectF bounds : builtInWidgetBounds.values()) {
                if (x >= bounds.left + pageOffsetPixels &&
                        x < bounds.right + pageOffsetPixels &&
                        y >= bounds.top && y < bounds.bottom) return true;
            }
            return false;
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            if (editMode) {
                int step = dpToPixels(GRID_SIZE_DP);
                for (int x = step; x < getWidth(); x += step) {
                    canvas.drawLine(x, 0, x, getHeight(), gridPaint);
                }
                for (int y = step; y < getHeight(); y += step) {
                    canvas.drawLine(0, y, getWidth(), y, gridPaint);
                }
            }
            super.dispatchDraw(canvas);
        }
    }

    private void dispatchWidgetGeometry(int widgetId, int x, int y, int width, int height) {
        Map<String, Object> response = new HashMap<>();
        response.put("id", widgetId);
        response.put("x", x);
        response.put("y", y);
        response.put("width", width);
        response.put("height", height);
        response.put("layoutMode", boundsFor(widgetId).layoutMode);
        SystemDispatcher.dispatch("volla.launcher.androidWidgetLayoutChanged", response);
    }

    private static final class WidgetBounds {
        final int left;
        final int top;
        int right;
        int bottom;
        final String layoutMode;

        WidgetBounds(int left, int top, int right, int bottom, String layoutMode) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.layoutMode = layoutMode;
        }
    }

}
