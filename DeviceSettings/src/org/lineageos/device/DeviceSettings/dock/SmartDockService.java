/*
 * Copyright (C) 2024 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.lineageos.device.DeviceSettings.dock;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.LruCache;
import android.util.Patterns;
import android.view.ContextThemeWrapper;
import android.view.Display;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.FileProvider;
import androidx.preference.PreferenceManager;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.lineageos.device.DeviceSettings.DeviceSettingsActivity;
import org.lineageos.device.DeviceSettings.R;

import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

public class SmartDockService extends Service implements DockDatabase.OnDataChangedListener {

    private static final String TAG = "SmartDockService";
    private static final int NOTIFICATION_ID = 2002;
    private static final String CHANNEL_ID = "smart_dock_silent_channel";

    public static final String KEY_DOCK_ENABLE = "dock_sidebar_enable";
    public static final String KEY_HANDLE_POSITION = "dock_handle_position"; // "right" or "left"
    public static final String KEY_AUTO_FADE = "dock_auto_fade";
    private static final String KEY_HANDLE_Y = "dock_handle_y_pos";

    private WindowManager mWindowManager;
    private View mPillHandle;
    private View mShelfWindow;
    private boolean mIsShelfExpanded = false;

    private int mRotation = -1;
    private int mScreenWidth;
    private int mScreenHeight;
    private int mNaturalWidth;
    private int mNaturalHeight;
    private float mLastTouchX;
    private float mLastTouchY;
    private boolean mIsPillDragging = false;
    private boolean mIsRightEdge = true;   // in portrait
    private boolean mAutoFade = true;

    private int mPillNormalWidth;
    private int mPillNormalHeight;
    private int mPillExpandedWidth;
    private int mPillExpandedHeight;
    private int mPillCurrentY;   // in portrait

    private final DisplayManager.DisplayListener mDisplayListener =
            new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayChanged(int displayId) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                onScreenChanged();
            }
        }

        @Override
        public void onDisplayAdded(int displayId) {
        }

        @Override
        public void onDisplayRemoved(int displayId) {
        }
    };


    private final LruCache<String, Bitmap> mThumbnailCache =
            new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 1024 / 8)) {
                @Override
                protected int sizeOf(String key, Bitmap bitmap) {
                    return bitmap.getByteCount() / 1024;
                }
            };


    private Handler mHandler = new Handler(Looper.getMainLooper());
    private SharedPreferences mPrefs;
    private DockDatabase mDatabase;
    private DockContentManager mContentManager;

    private boolean mIsActiveDragSession = false;

    private final Runnable mFadeHandleTask = () -> {
        if (mPillHandle != null && mAutoFade && !mIsShelfExpanded && !mIsActiveDragSession) {
            mPillHandle.animate().alpha(0.25f).setDuration(400).start();
        }
    };

    public static void restoreState(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        boolean enabled = prefs.getBoolean(KEY_DOCK_ENABLE, false);
        if (enabled) {
            Intent intent = new Intent(context, SmartDockService.class);
            intent.putExtra("enable", true);
            try {
                context.startService(intent);
                Log.i(TAG, "SmartDockService restored and started on boot");
            } catch (Exception e) {
                Log.e(TAG, "Failed to start SmartDockService on boot", e);
            }
        } else {
            Log.d(TAG, "SmartDockService disabled in settings, skipping start on boot");
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mPrefs = PreferenceManager.getDefaultSharedPreferences(this);
        mDatabase = DockDatabase.getInstance(this);
        mContentManager = new DockContentManager(this);
        mDatabase.addListener(this);

        mWindowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        readScreen();

        mIsRightEdge = "right".equals(mPrefs.getString(KEY_HANDLE_POSITION, "right"));
        mAutoFade = mPrefs.getBoolean(KEY_AUTO_FADE, true);

        dismissLegacyNotification();
        createPillHandle();
        // Not onConfigurationChanged: turning from one landscape side to the other skips it.
        getSystemService(DisplayManager.class).registerDisplayListener(mDisplayListener, mHandler);
    }

    /** Rotation, size and natural (portrait) size of the screen. True when one of them changed. */
    private boolean readScreen() {
        Display display = mWindowManager.getDefaultDisplay();
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        int rotation = display.getRotation();
        if (rotation == mRotation && metrics.widthPixels == mScreenWidth
                && metrics.heightPixels == mScreenHeight) {
            return false;
        }
        mRotation = rotation;
        mScreenWidth = metrics.widthPixels;
        mScreenHeight = metrics.heightPixels;
        boolean turned = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        mNaturalWidth = turned ? mScreenHeight : mScreenWidth;
        mNaturalHeight = turned ? mScreenWidth : mScreenHeight;
        return true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean enabled = mPrefs.getBoolean(KEY_DOCK_ENABLE, true);
        if (intent != null && intent.hasExtra("enable")) {
            enabled = intent.getBooleanExtra("enable", true);
        }
        if (!enabled) {
            stopSelf();
            return START_NOT_STICKY;
        }

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        getSystemService(DisplayManager.class).unregisterDisplayListener(mDisplayListener);
        mDatabase.removeListener(this);
        removePillHandle();
        removeShelfWindow();
        mThumbnailCache.evictAll();
        dismissLegacyNotification();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDataChanged() {
        mHandler.post(() -> {
            if (mShelfWindow != null && mIsShelfExpanded) {
                populateShelfItems();
            }
        });
    }

    /** The handle keeps its spot on the glass; an open shelf is put upright next to it. */
    private void onScreenChanged() {
        if (!readScreen() || mPillHandle == null) {
            return;
        }
        placePill(mIsActiveDragSession);
        if (mShelfWindow != null) {
            populateShelfItems();
            mWindowManager.updateViewLayout(mShelfWindow, getShelfParams());
        }
    }

    private void dismissLegacyNotification() {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.cancel(NOTIFICATION_ID);
                manager.deleteNotificationChannel(CHANNEL_ID);
                manager.deleteNotificationChannel("smart_dock_channel");
            }
        } catch (Throwable ignored) {
        }
    }

    private void resetHandleFadeTimer() {
        if (mPillHandle != null) {
            mPillHandle.animate().cancel();
            mPillHandle.setAlpha(1.0f);
            mHandler.removeCallbacks(mFadeHandleTask);
            if (mAutoFade && !mIsShelfExpanded && !mIsActiveDragSession) {
                mHandler.postDelayed(mFadeHandleTask, 3000);
            }
        }
    }

    // =========================================================================
    // Edge Pill Handle (Drag Target & Inward Swipe Trigger)
    // =========================================================================

    private void createPillHandle() {
        if (mPillHandle != null) return;

        LayoutInflater inflater = LayoutInflater.from(this);
        mPillHandle = inflater.inflate(R.layout.dock_pill_handle, null);

        float density = getResources().getDisplayMetrics().density;
        mPillNormalWidth = (int) (24 * density);
        mPillNormalHeight = (int) (80 * density);
        mPillExpandedWidth = (int) (84 * density);
        mPillExpandedHeight = (int) (180 * density);

        mPillCurrentY = clampPillY(mPrefs.getInt(KEY_HANDLE_Y, mNaturalHeight / 3));

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                mPillNormalWidth,
                mPillNormalHeight,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        setPillParams(params, false);

        setupPillTouchListener();
        setupPillDragListener();

        mWindowManager.addView(mPillHandle, params);
        turnGrip();
        resetHandleFadeTimer();
    }

    private int clampPillY(int y) {
        return Math.max(100, Math.min(mNaturalHeight - mPillNormalHeight - 100, y));
    }

    /** The screen edge the handle is on now: Gravity.LEFT, TOP, RIGHT or BOTTOM. */
    private int pillEdge() {
        switch (mRotation) {
            case Surface.ROTATION_90: return mIsRightEdge ? Gravity.TOP : Gravity.BOTTOM;
            case Surface.ROTATION_180: return mIsRightEdge ? Gravity.LEFT : Gravity.RIGHT;
            case Surface.ROTATION_270: return mIsRightEdge ? Gravity.BOTTOM : Gravity.TOP;
            default: return mIsRightEdge ? Gravity.RIGHT : Gravity.LEFT;
        }
    }

    /** Where the handle is on the screen now: { x, y, width, height }. */
    private int[] pillOnScreen(boolean expanded) {
        int w = expanded ? mPillExpandedWidth : mPillNormalWidth;
        int h = expanded ? mPillExpandedHeight : mPillNormalHeight;
        int y = Math.max(40, mPillCurrentY - (h - mPillNormalHeight) / 2);
        return DockGeometry.toScreen(mRotation, mNaturalWidth, mNaturalHeight,
                mIsRightEdge ? mNaturalWidth - w : 0, y, w, h);
    }

    private void setPillParams(WindowManager.LayoutParams params, boolean expanded) {
        int[] r = pillOnScreen(expanded);
        params.gravity = Gravity.LEFT | Gravity.TOP;
        params.x = r[0];
        params.y = r[1];
        params.width = r[2];
        params.height = r[3];
        // On the top edge the status bar would take the touches: stay right below it while it shows.
        params.setFitInsetsTypes(pillEdge() == Gravity.TOP ? WindowInsets.Type.statusBars() : 0);
    }

    private void placePill(boolean expanded) {
        WindowManager.LayoutParams params = getPillParams();
        setPillParams(params, expanded);
        mWindowManager.updateViewLayout(mPillHandle, params);
        turnGrip();
    }

    /** The grip line runs along the edge. */
    private void turnGrip() {
        View grip = mPillHandle.findViewById(R.id.dock_pill_grip);
        ViewGroup.LayoutParams lp = grip.getLayoutParams();
        int length = Math.max(lp.width, lp.height);
        int thickness = Math.min(lp.width, lp.height);
        boolean lying = mRotation == Surface.ROTATION_90 || mRotation == Surface.ROTATION_270;
        lp.width = lying ? length : thickness;
        lp.height = lying ? thickness : length;
        grip.setLayoutParams(lp);
    }

    private void removePillHandle() {
        if (mPillHandle != null) {
            mWindowManager.removeView(mPillHandle);
            mPillHandle = null;
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupPillTouchListener() {
        mPillHandle.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    mLastTouchX = event.getRawX();
                    mLastTouchY = event.getRawY();
                    mIsPillDragging = false;
                    resetHandleFadeTimer();
                    return true;

                case MotionEvent.ACTION_MOVE:
                    float totalDx = event.getRawX() - mLastTouchX;
                    float totalDy = event.getRawY() - mLastTouchY;
                    if (!mIsPillDragging && (Math.abs(totalDx) > 16 || Math.abs(totalDy) > 16)) {
                        mIsPillDragging = true;
                    }
                    if (mIsPillDragging) {
                        WindowManager.LayoutParams params = getPillParams();
                        params.setFitInsetsTypes(0);
                        params.x = (int) Math.max(0, Math.min(mScreenWidth - params.width, event.getRawX() - params.width / 2.0f));
                        params.y = (int) Math.max(40, Math.min(mScreenHeight - params.height - 40, event.getRawY() - params.height / 2.0f));
                        mWindowManager.updateViewLayout(mPillHandle, params);
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    float[] down = DockGeometry.toNatural(mRotation, mNaturalWidth, mNaturalHeight,
                            mLastTouchX, mLastTouchY);
                    float[] up = DockGeometry.toNatural(mRotation, mNaturalWidth, mNaturalHeight,
                            event.getRawX(), event.getRawY());
                    float swipeX = up[0] - down[0];
                    boolean inwardSwipe = mIsRightEdge ? (swipeX < -20) : (swipeX > 20);
                    long touchDuration = event.getEventTime() - event.getDownTime();

                    if (!mIsPillDragging || (inwardSwipe && touchDuration < 300)) {
                        snapPillToEdge(mIsRightEdge, mPillCurrentY);
                        toggleShelfWindow();
                    } else {
                        snapPillToEdge(up[0] >= mNaturalWidth / 2.0f,
                                clampPillY((int) (up[1] - mPillNormalHeight / 2.0f)));
                        playHapticTick();
                    }
                    resetHandleFadeTimer();
                    return true;
            }
            return false;
        });
    }

    private void snapPillToEdge(boolean rightEdge, int y) {
        if (mPillHandle == null) return;
        mIsRightEdge = rightEdge;
        mPillCurrentY = y;

        placePill(false);

        mPrefs.edit()
                .putString(KEY_HANDLE_POSITION, mIsRightEdge ? "right" : "left")
                .putInt(KEY_HANDLE_Y, mPillCurrentY)
                .apply();
    }

    private void setupPillDragListener() {
        mPillHandle.setOnDragListener((v, event) -> {
            View pillBody = mPillHandle != null ? mPillHandle.findViewById(R.id.dock_pill_body) : null;
            switch (event.getAction()) {
                case DragEvent.ACTION_DRAG_STARTED:
                    mIsActiveDragSession = true;
                    mHandler.removeCallbacks(mFadeHandleTask);
                    if (mPillHandle != null) {
                        mPillHandle.animate().cancel();
                        mPillHandle.setAlpha(1.0f);
                    }
                    expandPillForDrop();
                    return true;

                case DragEvent.ACTION_DRAG_ENTERED:
                    mIsActiveDragSession = true;
                    mHandler.removeCallbacks(mFadeHandleTask);
                    if (mPillHandle != null) {
                        mPillHandle.animate().cancel();
                        mPillHandle.setAlpha(1.0f);
                    }
                    playHapticTick();
                    if (pillBody != null) {
                        pillBody.animate().scaleX(1.05f).scaleY(1.05f).setDuration(120).start();
                    }
                    return true;

                case DragEvent.ACTION_DRAG_EXITED:
                    if (pillBody != null) {
                        pillBody.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
                    }
                    return true;

                case DragEvent.ACTION_DROP:
                    mIsActiveDragSession = false;
                    collapsePillFromDrop();
                    boolean ingested = mContentManager.ingestDrop(event);
                    resetHandleFadeTimer();
                    return ingested;

                case DragEvent.ACTION_DRAG_ENDED:
                    mIsActiveDragSession = false;
                    collapsePillFromDrop();
                    resetHandleFadeTimer();
                    return true;
            }
            return false;
        });
    }

    private void expandPillForDrop() {
        if (mPillHandle == null) return;
        mPillHandle.animate().cancel();
        mPillHandle.setAlpha(1.0f);
        mHandler.removeCallbacks(mFadeHandleTask);
        placePill(true);

        View pillBody = mPillHandle.findViewById(R.id.dock_pill_body);
        View grip = mPillHandle.findViewById(R.id.dock_pill_grip);
        View dropContainer = mPillHandle.findViewById(R.id.dock_pill_drop_container);

        if (pillBody != null) {
            pillBody.setBackgroundResource(R.drawable.dock_drop_zone_bg);
        }
        if (grip != null) grip.setVisibility(View.GONE);
        if (dropContainer != null) dropContainer.setVisibility(View.VISIBLE);
    }

    private void collapsePillFromDrop() {
        if (mPillHandle == null) return;
        mPillHandle.animate().cancel();
        mPillHandle.setAlpha(1.0f);
        placePill(false);

        View pillBody = mPillHandle.findViewById(R.id.dock_pill_body);
        View grip = mPillHandle.findViewById(R.id.dock_pill_grip);
        View dropContainer = mPillHandle.findViewById(R.id.dock_pill_drop_container);

        if (pillBody != null) {
            pillBody.animate().scaleX(1.0f).scaleY(1.0f).setDuration(150).start();
            pillBody.setBackgroundResource(R.drawable.dock_pill_handle_bg);
        }
        if (grip != null) grip.setVisibility(View.VISIBLE);
        if (dropContainer != null) dropContainer.setVisibility(View.GONE);
    }

    private WindowManager.LayoutParams getPillParams() {
        return (WindowManager.LayoutParams) mPillHandle.getLayoutParams();
    }

    // =========================================================================
    // Floating Dock Shelf Window
    // =========================================================================

    private void toggleShelfWindow() {
        if (mIsShelfExpanded) {
            collapseShelfWindow();
        } else {
            expandShelfWindow();
        }
    }

    /** The shelf's place: next to the handle, on the same edge, inside the screen. */
    private WindowManager.LayoutParams getShelfParams() {
        float density = getResources().getDisplayMetrics().density;
        int width = (int) (240 * density);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT);
        int[] pill = pillOnScreen(false);
        int margin = (int) (6 * density);
        int edge = pillEdge();
        if (edge == Gravity.TOP || edge == Gravity.BOTTOM) {
            params.gravity = Gravity.LEFT | edge;
            params.x = Math.max(margin, Math.min(mScreenWidth - width - margin,
                    pill[0] + (pill[2] - width) / 2));
            params.y = margin;
        } else {
            params.gravity = edge | Gravity.TOP;
            params.x = margin;
            int maxY = Math.max(0, mScreenHeight - (int) (560 * density));
            params.y = Math.max((int) (24 * density),
                    Math.min(maxY, pill[1] - (int) (40 * density)));
        }
        return params;
    }

    /** The shelf: a fixed panel next to the handle with one list of everything saved. */
    private void expandShelfWindow() {
        if (mShelfWindow != null) return;

        Context themedContext = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_DayNight);
        mShelfWindow = LayoutInflater.from(themedContext).inflate(R.layout.dock_shelf_window, null);

        View btnClose = mShelfWindow.findViewById(R.id.dock_shelf_btn_close);
        View btnClear = mShelfWindow.findViewById(R.id.dock_shelf_btn_clear);
        if (btnClose != null) btnClose.setOnClickListener(v -> collapseShelfWindow());
        if (btnClear != null) btnClear.setOnClickListener(v -> showClearConfirmationDialog());

        RecyclerView list = mShelfWindow.findViewById(R.id.dock_items_list);
        list.setLayoutManager(new LinearLayoutManager(themedContext));
        mAdapter = new ItemAdapter(themedContext);
        list.setAdapter(mAdapter);
        new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(0,
                ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT) {
            @Override
            public boolean onMove(RecyclerView rv, RecyclerView.ViewHolder vh,
                    RecyclerView.ViewHolder target) {
                return false;
            }

            @Override
            public void onSwiped(RecyclerView.ViewHolder vh, int direction) {
                int pos = vh.getBindingAdapterPosition();
                if (pos < 0 || pos >= mItems.size()) return;
                DockItem item = mItems.remove(pos);
                mAdapter.notifyItemRemoved(pos);
                if (item.thumbnailPath != null) {
                    mThumbnailCache.remove(item.thumbnailPath);
                }
                mDatabase.deleteItem(item.id);   // listener refreshes the list
                playHapticTick();
            }
        }).attachToRecyclerView(list);

        if (mShelfWindow instanceof DockShelfLayout) {
            DockShelfLayout shelf = (DockShelfLayout) mShelfWindow;
            shelf.setFocusable(true);
            shelf.setFocusableInTouchMode(true);
            shelf.requestFocus();
            shelf.setOnBackPressedListener(this::collapseShelfWindow);
        }
        mShelfWindow.setOnTouchListener((v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_OUTSIDE) {
                collapseShelfWindow();
                return true;
            }
            return false;
        });

        populateShelfItems();
        mWindowManager.addView(mShelfWindow, getShelfParams());
        mIsShelfExpanded = true;
        resetHandleFadeTimer();
    }

    private void collapseShelfWindow() {
        removeShelfWindow();
        resetHandleFadeTimer();
    }

    private void removeShelfWindow() {
        if (mShelfWindow != null) {
            mWindowManager.removeView(mShelfWindow);
            mShelfWindow = null;
        }
        mAdapter = null;
        mIsShelfExpanded = false;
    }

    private void showClearConfirmationDialog() {
        if (mDatabase.getItemCount() == 0) {
            return;
        }
        Context themedContext = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        AlertDialog dialog = new AlertDialog.Builder(themedContext)
                .setTitle(R.string.dock_clear_all)
                .setMessage(R.string.dock_clear_confirm)
                .setPositiveButton(R.string.dock_clear_all, (d, which) -> {
                    mThumbnailCache.evictAll();
                    mDatabase.clearAll();
                    playHapticTick();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
        }
        dialog.show();
    }

    /** Reloads the list from the database (newest first) and the header count. */
    private void populateShelfItems() {
        if (mShelfWindow == null || mAdapter == null) return;
        mItems.clear();
        for (DockItem item : mDatabase.getAllItems()) {
            if (item.type == DockItem.TYPE_IMAGE
                    || (item.textContent != null && !item.textContent.trim().isEmpty())) {
                mItems.add(item);
            }
        }
        mItems.sort((a, b) -> Long.compare(b.timestamp, a.timestamp));
        mAdapter.notifyDataSetChanged();

        int count = mItems.size();
        View empty = mShelfWindow.findViewById(R.id.dock_shelf_empty);
        RecyclerView list = mShelfWindow.findViewById(R.id.dock_items_list);
        View btnClear = mShelfWindow.findViewById(R.id.dock_shelf_btn_clear);
        TextView badge = mShelfWindow.findViewById(R.id.dock_shelf_badge);
        empty.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
        list.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
        btnClear.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
        badge.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
        badge.setText(String.valueOf(count));
        // ponytail: rows counted as 66 dp each, 460 dp at most, then the list scrolls
        float density = getResources().getDisplayMetrics().density;
        ViewGroup.LayoutParams lp = list.getLayoutParams();
        // In landscape fewer rows fit: 120 dp are for the header, the bars and the margins
        int most = Math.min((int) (460 * density), mScreenHeight - (int) (120 * density));
        lp.height = count * 66 * density > most ? most : ViewGroup.LayoutParams.WRAP_CONTENT;
        list.setLayoutParams(lp);
    }

    private final List<DockItem> mItems = new ArrayList<>();
    private ItemAdapter mAdapter;

    private final class ItemAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private final LayoutInflater mInflater;

        ItemAdapter(Context themedContext) {
            mInflater = LayoutInflater.from(themedContext);
        }

        @Override
        public int getItemCount() {
            return mItems.size();
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            return new RecyclerView.ViewHolder(
                    mInflater.inflate(R.layout.dock_item_row, parent, false)) {};
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            bindRow(holder.itemView, mItems.get(position));
        }
    }

    /** Icon, text and actions of one row. */
    private void bindRow(View row, DockItem item) {
        ImageView icon = row.findViewById(R.id.dock_row_icon);
        TextView title = row.findViewById(R.id.dock_row_title);
        TextView subtitle = row.findViewById(R.id.dock_row_subtitle);
        View share = row.findViewById(R.id.dock_row_share);

        String source = item.sourceLabel != null ? item.sourceLabel
                : (item.sourcePackage != null ? item.sourcePackage : "");
        subtitle.setText(source.isEmpty() ? item.getFormattedTime()
                : source + " · " + item.getFormattedTime());

        if (item.type == DockItem.TYPE_IMAGE) {
            Bitmap bmp = loadThumbnailBitmap(item.thumbnailPath != null ? item.thumbnailPath : item.filePath);
            if (bmp != null) {
                icon.setImageBitmap(bmp);
            } else {
                icon.setImageResource(R.drawable.ic_dock_empty);
            }
            title.setText(R.string.dock_item_image);
            row.setOnClickListener(v -> openImage(item));
            share.setOnClickListener(v -> shareImage(item));
        } else if (isWebUrl(item.textContent)) {
            icon.setImageResource(R.drawable.ic_dock_link);
            title.setText(extractDomain(item.textContent) + "\n" + item.textContent.trim());
            row.setOnClickListener(v -> openWebLink(item.textContent));
            share.setOnClickListener(v -> shareText(item.textContent));
        } else {
            Drawable appIcon = mContentManager.getAppIcon(item.sourcePackage);
            if (appIcon != null) {
                icon.setImageDrawable(appIcon);
            } else {
                icon.setImageResource(R.drawable.ic_dock_copy);
            }
            title.setText(item.textContent.trim());
            row.setOnClickListener(v -> copyTextToClipboard(item.textContent));
            share.setOnClickListener(v -> shareText(item.textContent));
        }
        row.setOnLongClickListener(v -> {
            startDragOut(v, item);
            return true;
        });
    }

    /** Opens an image in the user's gallery app. */
    private void openImage(DockItem item) {
        if (item.filePath == null) return;
        File f = new File(item.filePath);
        if (!f.exists()) return;
        Uri uri = FileProvider.getUriForFile(this, DockFileProvider.AUTHORITY, f);
        Intent intent = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, item.mimeType != null ? item.mimeType : "image/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
            collapseShelfWindow();
        } catch (Exception e) {
            Toast.makeText(this, R.string.dock_open_failed, Toast.LENGTH_SHORT).show();
        }
    }

    public static boolean isWebUrl(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("ftp://")) {
            return true;
        }
        if (trimmed.startsWith("www.") && trimmed.length() > 5) {
            return true;
        }
        return Patterns.WEB_URL.matcher(trimmed).matches();
    }

    public static String extractDomain(String text) {
        if (text == null) return "Web link";
        try {
            String trimmed = text.trim();
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://") && !trimmed.startsWith("ftp://")) {
                trimmed = "https://" + trimmed;
            }
            URI uri = new URI(trimmed);
            String host = uri.getHost();
            if (host != null) {
                return host.startsWith("www.") ? host.substring(4) : host;
            }
        } catch (Exception ignored) {}
        return "Web link";
    }

    private void openWebLink(String url) {
        if (url == null || url.trim().isEmpty()) return;
        try {
            String target = url.trim();
            if (!target.startsWith("http://") && !target.startsWith("https://") && !target.startsWith("ftp://")) {
                target = "https://" + target;
            }
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            collapseShelfWindow();
        } catch (Exception e) {
            Toast.makeText(this, "Could not open link", Toast.LENGTH_SHORT).show();
        }
    }

    private void copyTextToClipboard(String text) {
        if (text == null) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("dock_copy", text));
            Toast.makeText(this, R.string.dock_copied_toast, Toast.LENGTH_SHORT).show();
            playHapticTick();
        }
    }

    private void shareText(String text) {
        if (text == null) return;
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, text);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(Intent.createChooser(intent, getString(R.string.dock_title))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void shareImage(DockItem item) {
        if (item.filePath == null) return;
        File f = new File(item.filePath);
        if (!f.exists()) return;
        Uri contentUri = FileProvider.getUriForFile(this, DockFileProvider.AUTHORITY, f);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType(item.mimeType != null ? item.mimeType : "image/*");
        intent.putExtra(Intent.EXTRA_STREAM, contentUri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(Intent.createChooser(intent, getString(R.string.dock_title))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void startDragOut(View view, DockItem item) {
        ClipData clipData;
        if (item.type == DockItem.TYPE_IMAGE && item.filePath != null) {
            File f = new File(item.filePath);
            if (!f.exists()) return;
            Uri contentUri = FileProvider.getUriForFile(this, DockFileProvider.AUTHORITY, f);
            String mime = item.mimeType != null ? item.mimeType : getContentResolver().getType(contentUri);
            if (mime == null) mime = "image/jpeg";
            ClipDescription desc = new ClipDescription(f.getName(), new String[]{mime, "image/*"});
            ClipData.Item clipItem = new ClipData.Item(contentUri);
            clipData = new ClipData(desc, clipItem);
        } else {
            if (item.textContent == null) return;
            if (isWebUrl(item.textContent)) {
                ClipDescription desc = new ClipDescription("dock_link", new String[]{
                        ClipDescription.MIMETYPE_TEXT_PLAIN,
                        ClipDescription.MIMETYPE_TEXT_URILIST
                });
                ClipData.Item clipItem = new ClipData.Item(
                        item.textContent,
                        null,
                        Uri.parse(item.textContent)
                );
                clipData = new ClipData(desc, clipItem);
            } else {
                clipData = ClipData.newPlainText("dock_text", item.textContent);
            }
        }

        View.DragShadowBuilder shadow = new View.DragShadowBuilder(view) {
            @Override
            public void onProvideShadowMetrics(Point outShadowSize, Point outShadowTouchPoint) {
                super.onProvideShadowMetrics(outShadowSize, outShadowTouchPoint);
                outShadowTouchPoint.set(outShadowSize.x / 2, outShadowSize.y / 2);
            }
        };

        int flags = View.DRAG_FLAG_GLOBAL | View.DRAG_FLAG_GLOBAL_URI_READ;
        boolean started = view.startDragAndDrop(clipData, shadow, item, flags);
        if (started) {
            // Temporarily minimize the dock shelf so user can drop cleanly into underlying app
            collapseShelfWindow();
        }
        playHapticTick();
    }


    private Bitmap loadThumbnailBitmap(String path) {
        if (path == null) return null;
        Bitmap cached = mThumbnailCache.get(path);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }
        Bitmap decoded = decodeSampledBitmap(path, 240, 240);
        if (decoded != null) {
            mThumbnailCache.put(path, decoded);
        }
        return decoded;
    }

    private Bitmap decodeSampledBitmap(String path, int reqWidth, int reqHeight) {
        if (path == null) return null;
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, options);

            int height = options.outHeight;
            int width = options.outWidth;
            int inSampleSize = 1;

            if (height > reqHeight || width > reqWidth) {
                final int halfHeight = height / 2;
                final int halfWidth = width / 2;
                while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                    inSampleSize *= 2;
                }
            }

            options.inSampleSize = Math.max(1, inSampleSize);
            options.inJustDecodeBounds = false;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeFile(path, options);
        } catch (Throwable t) {
            Log.e(TAG, "Error decoding sampled bitmap: " + path, t);
            return null;
        }
    }

    private void playHapticTick() {
        try {
            Vibrator vibrator = getSystemService(Vibrator.class);
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK));
            }
        } catch (Throwable ignored) {
        }
    }
}
