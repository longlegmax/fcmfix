package com.kooritea.fcmfix;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.InputType;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.kooritea.fcmfix.util.FcmFixConfig;
import com.kooritea.fcmfix.util.FcmFixConfigStore;
import com.kooritea.fcmfix.util.FreezeStateHelper;

import java.text.Collator;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Secondary screen for selecting currently disabled/hidden/suspended packages that are allowed
 * to be silently unfrozen on FCM arrival and re-frozen after a configurable delay.
 */
public class FrozenAppsActivity extends AppCompatActivity implements FcmFixConfigStore.Listener {
    private static final String TAG = "FrozenAppsActivity";
    private static final int MENU_ID_ONLY_FCM = 1001;
    private static final int MENU_ID_REFRESH = 1002;
    private static final int MENU_ID_SELECT_ELIGIBLE = 1003;
    private static final int MENU_ID_CLEAR_LIST = 1004;

    private final ExecutorService loadExecutor = Executors.newSingleThreadExecutor();
    private final List<FrozenAppEntry> allEntries = new ArrayList<>();
    private final List<FrozenAppEntry> displayedEntries = new ArrayList<>();

    private SwitchCompat switchEnable;
    private TextView tvDelayValue;
    private TextView tvEmpty;
    private ProgressBar progressBar;
    private RecyclerView recyclerView;
    private FrozenAppsAdapter adapter;

    private boolean onlyShowFcm = false;
    private boolean isLoading = false;
    private int loadGeneration = 0;
    private boolean updatingToggleProgrammatically = false;
    private boolean loadedWithConnectedService = false;
    private FcmFixConfig.Snapshot configSnapshot = new FcmFixConfig.Snapshot();

    private static final class FrozenAppEntry {
        final String name;
        final String packageName;
        final Drawable icon;
        final FreezeStateHelper.AppFreezeState freezeState;
        final boolean includeFcm;
        boolean inSystemUnfreezeList;
        boolean inMainAllowList;

        FrozenAppEntry(
                String name,
                String packageName,
                Drawable icon,
                FreezeStateHelper.AppFreezeState freezeState,
                boolean includeFcm,
                boolean inSystemUnfreezeList,
                boolean inMainAllowList
        ) {
            this.name = name;
            this.packageName = packageName;
            this.icon = icon;
            this.freezeState = freezeState;
            this.includeFcm = includeFcm;
            this.inSystemUnfreezeList = inSystemUnfreezeList;
            this.inMainAllowList = inMainAllowList;
        }
    }

    private final class FrozenAppsAdapter extends RecyclerView.Adapter<FrozenAppsAdapter.ViewHolder> {

        final class ViewHolder extends RecyclerView.ViewHolder {
            final View root;
            final ImageView icon;
            final TextView name;
            final TextView packageName;
            final TextView includeFcm;
            final TextView freezeStateBadge;
            final TextView missingAllowListBadge;
            final CheckBox isAllow;

            ViewHolder(View view) {
                super(view);
                root = view;
                icon = view.findViewById(R.id.icon);
                name = view.findViewById(R.id.name);
                packageName = view.findViewById(R.id.packageName);
                includeFcm = view.findViewById(R.id.includeFcm);
                freezeStateBadge = view.findViewById(R.id.freezeStateBadge);
                missingAllowListBadge = view.findViewById(R.id.missingAllowListBadge);
                isAllow = view.findViewById(R.id.isAllow);
            }
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.frozen_app_item, parent, false);
            ViewHolder holder = new ViewHolder(view);
            holder.root.setOnClickListener(v -> {
                int pos = holder.getBindingAdapterPosition();
                if (pos == RecyclerView.NO_POSITION) {
                    return;
                }
                FrozenAppEntry entry = displayedEntries.get(pos);
                boolean targetChecked = !entry.inSystemUnfreezeList;
                boolean saved = updateConfigSafely(snapshot -> {
                    if (targetChecked) {
                        snapshot.systemUnfreezeAllowList.add(entry.packageName);
                    } else {
                        snapshot.systemUnfreezeAllowList.remove(entry.packageName);
                    }
                });
                if (saved) {
                    entry.inSystemUnfreezeList = targetChecked;
                    notifyItemChanged(pos);
                }
            });
            return holder;
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            FrozenAppEntry entry = displayedEntries.get(position);
            holder.icon.setImageDrawable(entry.icon);
            holder.name.setText(entry.name);
            holder.packageName.setText(entry.packageName);
            holder.includeFcm.setVisibility(entry.includeFcm ? View.VISIBLE : View.GONE);
            holder.freezeStateBadge.setText(entry.freezeState.formatStateLabel());
            holder.freezeStateBadge.setTextColor(
                    entry.freezeState.isFrozen() ? Color.parseColor("#C62828") : Color.parseColor("#2E7D32")
            );
            holder.missingAllowListBadge.setVisibility(entry.inMainAllowList ? View.GONE : View.VISIBLE);
            holder.isAllow.setChecked(entry.inSystemUnfreezeList);
        }

        @Override
        public int getItemCount() {
            return displayedEntries.size();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_frozen_apps);

        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) {
            actionBar.setDisplayHomeAsUpEnabled(true);
            actionBar.setTitle(R.string.frozen_apps_title);
        }

        switchEnable = findViewById(R.id.switch_enable_system_frozen);
        tvDelayValue = findViewById(R.id.tv_refreeze_delay_value);
        tvEmpty = findViewById(R.id.tv_empty);
        progressBar = findViewById(R.id.progress_bar);
        recyclerView = findViewById(R.id.recycler_view);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        adapter = new FrozenAppsAdapter();
        recyclerView.setAdapter(adapter);

        switchEnable.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (updatingToggleProgrammatically) {
                return;
            }
            boolean saved = updateConfigSafely(snapshot -> snapshot.enableSystemFrozenApp = isChecked);
            if (!saved) {
                setMasterSwitchChecked(configSnapshot.enableSystemFrozenApp);
            }
        });

        findViewById(R.id.row_refreeze_delay).setOnClickListener(v -> showDelaySelectionDialog());

        FcmFixConfigStore.addListener(this);
        reloadAll();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshSnapshotAndEntries();
    }

    @Override
    protected void onDestroy() {
        FcmFixConfigStore.removeListener(this);
        loadExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onConfigServiceStateChanged(boolean connected) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (connected) {
            if (!loadedWithConnectedService) {
                reloadAll();
            } else {
                refreshSnapshotAndEntries();
            }
        }
    }

    private void refreshSnapshotAndEntries() {
        if (FcmFixConfigStore.isServiceConnected()) {
            configSnapshot = FcmFixConfigStore.readSnapshot();
        }
        bindHeaderState();
        syncFlagsFromSnapshot();
    }

    private void bindHeaderState() {
        setMasterSwitchChecked(configSnapshot.enableSystemFrozenApp);
        tvDelayValue.setText(getString(R.string.refreeze_delay_summary, configSnapshot.systemRefreezeDelaySeconds));
    }

    private void setMasterSwitchChecked(boolean checked) {
        updatingToggleProgrammatically = true;
        switchEnable.setChecked(checked);
        updatingToggleProgrammatically = false;
    }

    private void reloadAll() {
        if (isFinishing() || isDestroyed() || loadExecutor.isShutdown()) {
            return;
        }
        final int requestGeneration = ++loadGeneration;
        isLoading = true;
        progressBar.setVisibility(View.VISIBLE);
        recyclerView.setVisibility(View.GONE);
        tvEmpty.setVisibility(View.GONE);

        boolean connected = FcmFixConfigStore.isServiceConnected();
        if (connected) {
            configSnapshot = FcmFixConfigStore.readSnapshot();
        }
        loadedWithConnectedService = connected;
        bindHeaderState();
        final Set<String> systemAllowCopy = new HashSet<>(configSnapshot.systemUnfreezeAllowList);
        final Set<String> mainAllowCopy = new HashSet<>(configSnapshot.allowList);

        loadExecutor.submit(() -> {
            List<FrozenAppEntry> scanned;
            try {
                scanned = scanPackages(systemAllowCopy, mainAllowCopy);
            } catch (Throwable e) {
                Log.e(TAG, "scanPackages failed", e);
                scanned = new ArrayList<>();
            }
            final List<FrozenAppEntry> finalScanned = scanned;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || requestGeneration != loadGeneration) {
                    return;
                }
                isLoading = false;
                progressBar.setVisibility(View.GONE);
                allEntries.clear();
                allEntries.addAll(finalScanned);
                syncFlagsFromSnapshot();
            });
        });
    }

    private List<FrozenAppEntry> scanPackages(Set<String> systemAllow, Set<String> mainAllow) {
        PackageManager pm = getPackageManager();
        List<PackageInfo> packages = pm.getInstalledPackages(FreezeStateHelper.QUERY_ALL_WITH_RECEIVERS_FLAGS);
        List<FrozenAppEntry> result = new ArrayList<>();
        String selfPkg = getPackageName();

        if (packages != null) {
            for (PackageInfo pkgInfo : packages) {
                if (pkgInfo == null || pkgInfo.applicationInfo == null || selfPkg.equals(pkgInfo.packageName)) {
                    continue;
                }
                FreezeStateHelper.AppFreezeState freezeState = FreezeStateHelper.inspectApplicationInfo(pm, pkgInfo.applicationInfo);
                if (!freezeState.installedForUser) {
                    continue;
                }
                boolean inSystemList = systemAllow.contains(pkgInfo.packageName);
                if (!freezeState.isFrozen() && !inSystemList) {
                    continue;
                }
                String label = pkgInfo.packageName;
                Drawable icon = null;
                try {
                    CharSequence loadedLabel = pkgInfo.applicationInfo.loadLabel(pm);
                    if (loadedLabel != null) {
                        label = loadedLabel.toString();
                    }
                    icon = pkgInfo.applicationInfo.loadIcon(pm);
                } catch (Throwable e) {
                    Log.w(TAG, "Failed to load label/icon for " + pkgInfo.packageName, e);
                }
                boolean hasFcm = FreezeStateHelper.hasFcmReceiver(pkgInfo);
                boolean inMainAllow = mainAllow.contains(pkgInfo.packageName);
                result.add(new FrozenAppEntry(label, pkgInfo.packageName, icon, freezeState, hasFcm, inSystemList, inMainAllow));
            }
        }

        Collator collator = Collator.getInstance(Locale.getDefault());
        result.sort((a, b) -> {
            if (a.inSystemUnfreezeList != b.inSystemUnfreezeList) {
                return a.inSystemUnfreezeList ? -1 : 1;
            }
            if (a.freezeState.isFrozen() != b.freezeState.isFrozen()) {
                return a.freezeState.isFrozen() ? -1 : 1;
            }
            if (a.includeFcm != b.includeFcm) {
                return a.includeFcm ? -1 : 1;
            }
            return collator.compare(a.name, b.name);
        });
        return result;
    }

    @SuppressLint("NotifyDataSetChanged")
    private void syncFlagsFromSnapshot() {
        displayedEntries.clear();
        for (FrozenAppEntry entry : allEntries) {
            entry.inSystemUnfreezeList = configSnapshot.systemUnfreezeAllowList.contains(entry.packageName);
            entry.inMainAllowList = configSnapshot.allowList.contains(entry.packageName);
            if (!onlyShowFcm || entry.includeFcm || entry.inSystemUnfreezeList) {
                displayedEntries.add(entry);
            }
        }
        adapter.notifyDataSetChanged();
        if (!isLoading) {
            progressBar.setVisibility(View.GONE);
            boolean empty = displayedEntries.isEmpty();
            tvEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
            recyclerView.setVisibility(empty ? View.GONE : View.VISIBLE);
        }
    }

    private boolean updateConfigSafely(FcmFixConfigStore.Mutator mutator) {
        try {
            configSnapshot = FcmFixConfigStore.update(this, mutator);
            bindHeaderState();
            return true;
        } catch (Throwable e) {
            Log.e(TAG, "updateConfig failed", e);
            new AlertDialog.Builder(this)
                    .setTitle("更新配置文件失败")
                    .setMessage(e.getMessage())
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return false;
        }
    }

    private void showDelaySelectionDialog() {
        final int[] presets = {10, 15, 20, 30, 60};
        final String[] labels = {
                "10 秒",
                "15 秒",
                "20 秒（默认）",
                "30 秒",
                "60 秒",
                getString(R.string.refreeze_delay_custom)
        };
        int checkedIndex = -1;
        for (int i = 0; i < presets.length; i++) {
            if (presets[i] == configSnapshot.systemRefreezeDelaySeconds) {
                checkedIndex = i;
                break;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.refreeze_delay_dialog_title)
                .setSingleChoiceItems(labels, checkedIndex, (dialog, which) -> {
                    dialog.dismiss();
                    if (which < presets.length) {
                        int chosen = presets[which];
                        updateConfigSafely(s -> s.systemRefreezeDelaySeconds = chosen);
                    } else {
                        showCustomDelayDialog();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showCustomDelayDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint(R.string.refreeze_delay_custom_hint);
        input.setText(String.valueOf(configSnapshot.systemRefreezeDelaySeconds));
        input.setSelection(input.getText().length());

        new AlertDialog.Builder(this)
                .setTitle(R.string.refreeze_delay_custom)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String text = input.getText().toString().trim();
                    try {
                        int parsed = Integer.parseInt(text);
                        int clamped = FcmFixConfig.clampRefreezeDelaySeconds(parsed);
                        updateConfigSafely(s -> s.systemRefreezeDelaySeconds = clamped);
                    } catch (NumberFormatException e) {
                        new AlertDialog.Builder(this)
                                .setMessage(R.string.refreeze_delay_custom_hint)
                                .setPositiveButton(android.R.string.ok, null)
                                .show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, MENU_ID_ONLY_FCM, 0, R.string.menu_only_fcm).setCheckable(true);
        menu.add(0, MENU_ID_REFRESH, 1, R.string.menu_refresh);
        menu.add(0, MENU_ID_SELECT_ELIGIBLE, 2, R.string.menu_select_frozen_in_allowlist);
        menu.add(0, MENU_ID_CLEAR_LIST, 3, R.string.menu_clear_frozen_list);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        MenuItem onlyFcmItem = menu.findItem(MENU_ID_ONLY_FCM);
        if (onlyFcmItem != null) {
            onlyFcmItem.setChecked(onlyShowFcm);
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == android.R.id.home) {
            finish();
            return true;
        }
        if (id == MENU_ID_ONLY_FCM) {
            onlyShowFcm = !onlyShowFcm;
            syncFlagsFromSnapshot();
            invalidateOptionsMenu();
            return true;
        }
        if (id == MENU_ID_REFRESH) {
            reloadAll();
            return true;
        }
        if (id == MENU_ID_SELECT_ELIGIBLE) {
            if (isLoading) {
                return true;
            }
            boolean saved = updateConfigSafely(snapshot -> {
                for (FrozenAppEntry entry : allEntries) {
                    if (entry.freezeState.isFrozen() && snapshot.allowList.contains(entry.packageName)) {
                        snapshot.systemUnfreezeAllowList.add(entry.packageName);
                    }
                }
            });
            if (saved) {
                syncFlagsFromSnapshot();
            }
            return true;
        }
        if (id == MENU_ID_CLEAR_LIST) {
            if (isLoading) {
                return true;
            }
            boolean saved = updateConfigSafely(snapshot -> snapshot.systemUnfreezeAllowList.clear());
            if (saved) {
                syncFlagsFromSnapshot();
            }
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
