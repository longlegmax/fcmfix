package com.kooritea.fcmfix;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.ComponentCallbacks2;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.Log;
import android.util.LruCache;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.text.Collator;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import com.kooritea.fcmfix.util.FcmFixConfig;
import com.kooritea.fcmfix.util.FcmFixConfigStore;
import com.kooritea.fcmfix.util.FreezeStateHelper;
import com.kooritea.fcmfix.util.IceboxUtils;

public class MainActivity extends AppCompatActivity implements FcmFixConfigStore.Listener {
    private static final String TAG = "MainActivity";
    private static final int ICON_QUERY_FLAGS =
            PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.MATCH_UNINSTALLED_PACKAGES;
    private static final int ICON_SIZE_DP = 50;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService listExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "fcmfix-app-list");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService iconExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread thread = new Thread(r, "fcmfix-icon-loader");
        thread.setDaemon(true);
        return thread;
    });
    private final LruCache<String, Bitmap> iconCache = new LruCache<String, Bitmap>(calculateIconCacheSizeBytes()) {
        @Override
        protected int sizeOf(@NonNull String key, @NonNull Bitmap value) {
            return Math.max(1, value.getAllocationByteCount());
        }
    };

    private int iconSizePx;
    private AppListAdapter appListAdapter;
    Set<String> allowList = new HashSet<>();
    JSONObject config = new JSONObject();

    private static int calculateIconCacheSizeBytes() {
        long maxMemory = Runtime.getRuntime().maxMemory();
        long target = maxMemory / 16L;
        long minBytes = 2L * 1024L * 1024L;
        long maxBytes = 8L * 1024L * 1024L;
        return (int) Math.max(minBytes, Math.min(maxBytes, target));
    }

    @Override
    public void onConfigServiceStateChanged(boolean connected) {
        if (connected) {
            loadConfigFromRemotePreferences();
            if (appListAdapter != null) {
                appListAdapter.syncAllowFlags(this.allowList);
            }
            invalidateOptionsMenu();
        }
    }

    private void ensureDefaultConfigValues() {
        try {
            if (!this.config.has("allowList")) {
                this.config.put("allowList", new JSONArray());
            }
            if (!this.config.has("disableAutoCleanNotification")) {
                this.config.put("disableAutoCleanNotification", false);
            }
            if (!this.config.has("includeIceBoxDisableApp")) {
                this.config.put("includeIceBoxDisableApp", false);
            }
            if (!this.config.has("noResponseNotification")) {
                this.config.put("noResponseNotification", false);
            }
        } catch (JSONException e) {
            Log.e("ensureDefaultConfig", e.toString());
        }
    }

    private void loadConfigFromRemotePreferences() {
        ensureDefaultConfigValues();
        if (!FcmFixConfigStore.isServiceConnected()) {
            return;
        }
        FcmFixConfig.Snapshot snapshot = FcmFixConfigStore.readSnapshot();
        this.allowList.clear();
        this.allowList.addAll(snapshot.allowList);
        try {
            this.config.put("allowList", new JSONArray(this.allowList));
            this.config.put("disableAutoCleanNotification", snapshot.disableAutoCleanNotification);
            this.config.put("includeIceBoxDisableApp", snapshot.includeIceBoxDisableApp);
            this.config.put("noResponseNotification", snapshot.noResponseNotification);
        } catch (JSONException e) {
            Log.e("loadRemoteConfig", e.toString());
        }
    }

    private static final class AppInfo {
        final String name;
        final String packageName;
        boolean isAllow = false;
        boolean includeFcm = false;

        AppInfo(String name, String packageName) {
            this.name = name;
            this.packageName = packageName;
        }
    }

    private static void sortAppList(List<AppInfo> appList) {
        Collator localCompare = Collator.getInstance(Locale.getDefault());
        appList.sort((a1, a2) -> {
            if (a1.isAllow != a2.isAllow) {
                return a1.isAllow ? -1 : 1;
            }
            if (!a1.isAllow && a1.includeFcm != a2.includeFcm) {
                return a1.includeFcm ? -1 : 1;
            }
            return localCompare.compare(a1.name, a2.name);
        });
    }

    private List<AppInfo> scanAppList(Set<String> allowListSet) {
        List<AppInfo> result = new ArrayList<>();
        PackageManager packageManager = getPackageManager();
        List<PackageInfo> packages = packageManager.getInstalledPackages(PackageManager.GET_RECEIVERS | ICON_QUERY_FLAGS);
        if (packages != null) {
            for (PackageInfo packageInfo : packages) {
                if (packageInfo == null || packageInfo.applicationInfo == null || packageInfo.receivers == null) {
                    continue;
                }
                CharSequence label = packageInfo.applicationInfo.loadLabel(packageManager);
                String name = label != null ? label.toString() : packageInfo.packageName;
                AppInfo appInfo = new AppInfo(name, packageInfo.packageName);
                appInfo.includeFcm = FreezeStateHelper.hasFcmReceiver(packageInfo);
                appInfo.isAllow = allowListSet.contains(appInfo.packageName);
                result.add(appInfo);
            }
        }
        sortAppList(result);
        return result;
    }

    @Nullable
    private Bitmap loadScaledAppIcon(String packageName) {
        Drawable drawable;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(packageName, ICON_QUERY_FLAGS);
            drawable = info.loadIcon(pm);
        } catch (Throwable e) {
            Log.w(TAG, "Failed to load icon for " + packageName + ": " + e.getMessage());
            return null;
        }
        if (drawable == null) {
            return null;
        }
        return drawableToScaledBitmap(drawable, iconSizePx);
    }

    @Nullable
    private static Bitmap drawableToScaledBitmap(Drawable drawable, int maxSizePx) {
        int safeMax = maxSizePx > 0 ? maxSizePx : 128;
        try {
            if (drawable instanceof BitmapDrawable) {
                Bitmap bitmap = ((BitmapDrawable) drawable).getBitmap();
                if (bitmap != null && !bitmap.isRecycled()) {
                    int w = bitmap.getWidth();
                    int h = bitmap.getHeight();
                    if (w > 0 && h > 0) {
                        if (w <= safeMax && h <= safeMax) {
                            return bitmap;
                        }
                        if (bitmap.getConfig() == Bitmap.Config.HARDWARE) {
                            return bitmap;
                        }
                        float scale = Math.min((float) safeMax / w, (float) safeMax / h);
                        int outW = Math.max(1, Math.round(w * scale));
                        int outH = Math.max(1, Math.round(h * scale));
                        return Bitmap.createScaledBitmap(bitmap, outW, outH, true);
                    }
                }
            }
            int intrinsicW = drawable.getIntrinsicWidth();
            int intrinsicH = drawable.getIntrinsicHeight();
            int targetW = safeMax;
            int targetH = safeMax;
            if (intrinsicW > 0 && intrinsicH > 0) {
                float scale = Math.min((float) safeMax / intrinsicW, (float) safeMax / intrinsicH);
                targetW = Math.max(1, Math.round(intrinsicW * scale));
                targetH = Math.max(1, Math.round(intrinsicH * scale));
            }
            Bitmap output = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(output);
            drawable.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
            drawable.draw(canvas);
            return output;
        } catch (Throwable e) {
            Log.w(TAG, "Failed to render icon bitmap: " + e.getMessage());
            return null;
        }
    }

    private void requestIconLoad(AppListAdapter.ViewHolder holder, String packageName) {
        if (iconExecutor.isShutdown() || isFinishing() || isDestroyed()) {
            return;
        }
        final WeakReference<AppListAdapter.ViewHolder> holderRef = new WeakReference<>(holder);
        try {
            iconExecutor.submit(() -> {
                AppListAdapter.ViewHolder currentHolder = holderRef.get();
                if (currentHolder == null || !packageName.equals(currentHolder.boundPackageName) || isFinishing() || isDestroyed()) {
                    return;
                }
                Bitmap bitmap = iconCache.get(packageName);
                if (bitmap == null) {
                    bitmap = loadScaledAppIcon(packageName);
                    if (bitmap != null) {
                        iconCache.put(packageName, bitmap);
                    }
                }
                final Bitmap finalBitmap = bitmap;
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    AppListAdapter.ViewHolder target = holderRef.get();
                    if (target != null && packageName.equals(target.boundPackageName)) {
                        if (finalBitmap != null) {
                            target.icon.setImageBitmap(finalBitmap);
                        } else {
                            target.icon.setImageResource(android.R.drawable.sym_def_app_icon);
                        }
                    }
                });
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private class AppListAdapter extends RecyclerView.Adapter<AppListAdapter.ViewHolder> {

        private final List<AppInfo> mAppList;

        class ViewHolder extends RecyclerView.ViewHolder {
            View appView;
            ImageView icon;
            TextView name;
            TextView packageName;
            TextView includeFcm;
            CheckBox isAllow;
            volatile String boundPackageName;

            public ViewHolder(View view) {
                super(view);
                appView = view;
                icon = view.findViewById(R.id.icon);
                name = view.findViewById(R.id.name);
                packageName = view.findViewById(R.id.packageName);
                includeFcm = view.findViewById(R.id.includeFcm);
                isAllow = view.findViewById(R.id.isAllow);
            }
        }

        public AppListAdapter(List<AppInfo> appList) {
            this.mAppList = appList;
        }

        @NonNull
        @Override
        public AppListAdapter.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.app_item, parent, false);
            final ViewHolder holder = new ViewHolder(view);
            holder.appView.setOnClickListener(v -> {
                int position = holder.getBindingAdapterPosition();
                if (position == RecyclerView.NO_POSITION) {
                    return;
                }
                AppInfo appInfo = mAppList.get(position);
                boolean targetAllow = !appInfo.isAllow;
                boolean saved = targetAllow
                        ? addAppInAllowList(appInfo.packageName)
                        : deleteAppInAllowList(appInfo.packageName);
                if (saved) {
                    appInfo.isAllow = targetAllow;
                    notifyItemChanged(position);
                }
            });
            return holder;
        }

        @SuppressLint("NotifyDataSetChanged")
        public void syncAllowFlags(Set<String> latestAllowList) {
            boolean changed = false;
            for (AppInfo appInfo : mAppList) {
                boolean allowed = latestAllowList.contains(appInfo.packageName);
                if (appInfo.isAllow != allowed) {
                    appInfo.isAllow = allowed;
                    changed = true;
                }
            }
            if (changed) {
                sortAppList(mAppList);
                notifyDataSetChanged();
            }
        }

        @Override
        public void onBindViewHolder(@NonNull AppListAdapter.ViewHolder holder, int position) {
            AppInfo appInfo = mAppList.get(position);
            String pkg = appInfo.packageName;
            holder.boundPackageName = pkg;
            Bitmap cached = iconCache.get(pkg);
            if (cached != null) {
                holder.icon.setImageBitmap(cached);
            } else {
                holder.icon.setImageDrawable(null);
                requestIconLoad(holder, pkg);
            }
            holder.name.setText(appInfo.name);
            holder.packageName.setText(pkg);
            holder.includeFcm.setVisibility(appInfo.includeFcm ? View.VISIBLE : View.GONE);
            holder.isAllow.setChecked(appInfo.isAllow);
        }

        @Override
        public void onViewRecycled(@NonNull AppListAdapter.ViewHolder holder) {
            holder.boundPackageName = null;
            holder.icon.setImageDrawable(null);
            super.onViewRecycled(holder);
        }

        @Override
        public int getItemCount() {
            return mAppList.size();
        }
    }


    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        iconSizePx = Math.max(1, Math.round(ICON_SIZE_DP * getResources().getDisplayMetrics().density));
        RecyclerView recyclerView = findViewById(R.id.recycler_view);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));

        FcmFixConfigStore.addListener(this);

        try {
            if (ContextCompat.checkSelfPermission(this, IceboxUtils.SDK_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{IceboxUtils.SDK_PERMISSION}, IceboxUtils.REQUEST_CODE);
            }
        } catch (Throwable ignored) {
        }

        final Set<String> allowSnapshot = new HashSet<>(this.allowList);
        try {
            listExecutor.submit(() -> {
                List<AppInfo> scanned;
                try {
                    scanned = scanAppList(allowSnapshot);
                } catch (Throwable e) {
                    Log.e(TAG, "scanAppList failed", e);
                    scanned = new ArrayList<>();
                }
                final List<AppInfo> finalScanned = scanned;
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    appListAdapter = new AppListAdapter(finalScanned);
                    appListAdapter.syncAllowFlags(this.allowList);
                    recyclerView.setAdapter(appListAdapter);
                    findViewById(R.id.progress_bar).setVisibility(View.GONE);
                    recyclerView.setVisibility(View.VISIBLE);
                    if (finalScanned.isEmpty() || (finalScanned.size() == 1 && "com.kooritea.fcmfix".equals(finalScanned.get(0).packageName))) {
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("请在系统设置中授予读取应用列表权限")
                                .setMessage("或直接编辑" + getApplicationContext().getFilesDir().getAbsolutePath() + "/config.json(需重启生效)")
                                .setPositiveButton("确定", (dialog, which) -> {})
                                .show();
                    }
                });
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadConfigFromRemotePreferences();
        if (appListAdapter != null) {
            appListAdapter.syncAllowFlags(this.allowList);
        }
        invalidateOptionsMenu();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            iconCache.evictAll();
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            iconCache.trimToSize(iconCache.maxSize() / 2);
        }
    }

    @Override
    protected void onDestroy() {
        FcmFixConfigStore.removeListener(this);
        mainHandler.removeCallbacksAndMessages(null);
        listExecutor.shutdownNow();
        iconExecutor.shutdownNow();
        iconCache.evictAll();
        super.onDestroy();
    }

    @Nullable
    @Override
    public View onCreateView(@Nullable View parent, @NonNull String name, @NonNull Context context, @NonNull AttributeSet attrs) {
        return super.onCreateView(parent, name, context, attrs);
    }

    private boolean addAppInAllowList(String packageName){
        this.allowList.add(packageName);
        if (!this.updateConfig()) {
            this.allowList.remove(packageName);
            return false;
        }
        return true;
    }

    private boolean deleteAppInAllowList(String packageName){
        this.allowList.remove(packageName);
        if (!this.updateConfig()) {
            this.allowList.add(packageName);
            return false;
        }
        return true;
    }

    private boolean updateConfig(){
        try {
            boolean disableAutoClean = this.config.optBoolean("disableAutoCleanNotification", false);
            boolean includeIceBox = this.config.optBoolean("includeIceBoxDisableApp", false);
            boolean noResponse = this.config.optBoolean("noResponseNotification", false);
            Set<String> allowSnapshot = new HashSet<>(this.allowList);
            FcmFixConfig.Snapshot saved = FcmFixConfigStore.update(this, snapshot -> {
                snapshot.allowList.clear();
                snapshot.allowList.addAll(allowSnapshot);
                snapshot.disableAutoCleanNotification = disableAutoClean;
                snapshot.includeIceBoxDisableApp = includeIceBox;
                snapshot.noResponseNotification = noResponse;
            });
            this.config.put("allowList", new JSONArray(saved.allowList));
            return true;
        } catch (Throwable e) {
            Log.e("updateConfig",e.toString());
            new AlertDialog.Builder(this).setTitle("更新配置文件失败").setMessage(e.getMessage()).show();
            return false;
        }
    }

    @Override
    public boolean onCreateOptionsMenu (Menu menu){
//      menu.add("隐藏启动器图标").setCheckable(true);

        menu.add("阻止应用停止时自动清除通知").setCheckable(true);

        menu.add("允许唤醒被冰箱冻结的应用").setCheckable(true);

        menu.add(getString(R.string.frozen_apps_menu));

//        menu.add("目标无响应时代发提示通知").setCheckable(true);

        menu.add("全选包含 FCM 的应用");

        menu.add("打开FCM Diagnostics");
        return true;
    }

    @SuppressLint("NotifyDataSetChanged")
    @Override
    public final boolean onPrepareOptionsMenu(Menu menu) {
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if("隐藏启动器图标".equals(item.getTitle())){
                PackageManager packageManager = getPackageManager();
                item.setChecked(packageManager.getComponentEnabledSetting(new ComponentName("com.kooritea.fcmfix", "com.kooritea.fcmfix.Home")) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED);
            }
            if("阻止应用停止时自动清除通知".equals(item.getTitle())){
                try {
                    item.setChecked(this.config.getBoolean("disableAutoCleanNotification"));
                } catch (JSONException e) {
                    item.setChecked(false);
                }
            }
            if("允许唤醒被冰箱冻结的应用".equals(item.getTitle())){
                try {
                    item.setChecked(this.config.getBoolean("includeIceBoxDisableApp"));
                } catch (JSONException e) {
                    item.setChecked(false);
                }
            }
            if(getString(R.string.frozen_apps_menu).equals(item.getTitle())){
                item.setOnMenuItemClickListener(menuItem -> {
                    startActivity(new Intent(MainActivity.this, FrozenAppsActivity.class));
                    return true;
                });
            }
            if("目标无响应时代发提示通知".equals(item.getTitle())){
                try {
                    item.setChecked(this.config.getBoolean("noResponseNotification"));
                } catch (JSONException e) {
                    item.setChecked(false);
                }
            }
            if("全选包含 FCM 的应用".equals(item.getTitle())){
                item.setOnMenuItemClickListener(menuItem -> {
                    if (appListAdapter == null) {
                        return false;
                    }
                    Set<String> prevAllow = new HashSet<>(this.allowList);
                    for(AppInfo appInfo : appListAdapter.mAppList){
                        if(appInfo.includeFcm){
                            this.allowList.add(appInfo.packageName);
                        }
                    }
                    if (updateConfig()) {
                        appListAdapter.syncAllowFlags(this.allowList);
                    } else {
                        this.allowList.clear();
                        this.allowList.addAll(prevAllow);
                    }
                    return false;
                });
            }
            if("打开FCM Diagnostics".equals(item.getTitle())){
                item.setOnMenuItemClickListener(menuItem -> {
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    intent.setPackage("com.google.android.gms");
                    intent.setComponent(new ComponentName("com.google.android.gms","com.google.android.gms.gcm.GcmDiagnostics"));
                    startActivity(intent);
                    return false;
                });
            }
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public final boolean onOptionsItemSelected(MenuItem menuItem) {
        if(menuItem.getTitle().equals("隐藏启动器图标")){
            PackageManager packageManager = getPackageManager();
            packageManager.setComponentEnabledSetting(
                    new ComponentName("com.kooritea.fcmfix", "com.kooritea.fcmfix.Home"),
                    menuItem.isChecked() ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
            );
        }
        if(menuItem.getTitle().equals("阻止应用停止时自动清除通知")){
            boolean prev = this.config.optBoolean("disableAutoCleanNotification", false);
            try {
                this.config.put("disableAutoCleanNotification", !menuItem.isChecked());
                if (!this.updateConfig()) {
                    this.config.put("disableAutoCleanNotification", prev);
                }
            } catch (JSONException e) {
                Log.e("onOptionsItemSelected",e.toString());
            }
        }
        if(menuItem.getTitle().equals("允许唤醒被冰箱冻结的应用")){
            boolean prev = this.config.optBoolean("includeIceBoxDisableApp", false);
            try {
                this.config.put("includeIceBoxDisableApp", !menuItem.isChecked());
                if (!this.updateConfig()) {
                    this.config.put("includeIceBoxDisableApp", prev);
                }
            } catch (JSONException e) {
                Log.e("onOptionsItemSelected",e.toString());
            }
        }
        if(menuItem.getTitle().equals("目标无响应时代发提示通知")){
            boolean prev = this.config.optBoolean("noResponseNotification", false);
            try {
                this.config.put("noResponseNotification", !menuItem.isChecked());
                if (!this.updateConfig()) {
                    this.config.put("noResponseNotification", prev);
                }
            } catch (JSONException e) {
                Log.e("onOptionsItemSelected",e.toString());
            }
        }
        return true;
    }
}