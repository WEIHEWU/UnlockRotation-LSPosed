package com.weihe.unlockrotation;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * 模块配置界面：基于 libxposed RemotePreferences 实时配置开关与排除应用列表，无需重启生效。
 */
public class MainActivity extends Activity {
    // 与 MainHook 保持一致，避免在应用进程中加载继承 XposedModule 的 MainHook 类
    private static final String PREFS_GROUP = "unlock_rotation_prefs";
    private static final String KEY_MODULE_ENABLED = "module_enabled";
    private static final String KEY_EXCLUDE_HOME = "exclude_home_launcher";
    private static final String KEY_EXCLUDED_PACKAGES = "excluded_packages";

    private static final Set<String> DEFAULT_EXCLUDED_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "com.sec.android.app.camera",
            "com.sec.android.app.launcher",
            "com.samsung.android.incallui",
            "com.samsung.android.dialer",
            "com.android.systemui",
            "com.samsung.android.app.aodservice",
            "com.samsung.android.spay",
            "com.samsung.android.app.cocktailbarservice"
    )));

    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final List<AppItem> mAllApps = new ArrayList<>();
    private final List<AppItem> mFilteredApps = new ArrayList<>();
    private final Set<String> mExcludedPackages = new HashSet<>();

    private SharedPreferences mLocalPrefs;
    private volatile SharedPreferences mRemotePrefs;

    private TextView mStatusView;
    private TextView mSummaryView;
    private Switch mSwitchEnabled;
    private Switch mSwitchExcludeHome;
    private EditText mSearchInput;
    private CheckBox mCheckShowSystem;
    private AppListAdapter mAdapter;

    private boolean mModuleEnabled = true;
    private boolean mExcludeHome = true;
    private boolean mShowSystemApps = false;
    private String mSearchQuery = "";
    private boolean mSuppressSwitchCallback = false;

    private final XposedServiceHelper.OnServiceListener mServiceListener = new XposedServiceHelper.OnServiceListener() {
        @Override
        public void onServiceBind(XposedService service) {
            SharedPreferences remote = null;
            String statusText;
            try {
                remote = service.getRemotePreferences(PREFS_GROUP);
                statusText = "已激活 · " + service.getFrameworkName()
                        + " " + service.getFrameworkVersion()
                        + " (API " + service.getApiVersion() + ") · 修改实时生效";
            } catch (Throwable t) {
                statusText = "LSPosed 已连接，但 RemotePreferences 不可用：" + t.getMessage();
            }
            mRemotePrefs = remote;
            final SharedPreferences finalRemote = remote;
            final String finalStatus = statusText;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                updateStatusBanner(finalStatus, finalRemote != null);
                if (finalRemote != null) {
                    syncWithRemotePreferences(finalRemote);
                }
            });
        }

        @Override
        public void onServiceDied(XposedService service) {
            mRemotePrefs = null;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                updateStatusBanner("LSPosed 服务已断开，请检查模块状态", false);
            });
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mLocalPrefs = getSharedPreferences(PREFS_GROUP, MODE_PRIVATE);
        loadFromPrefs(mLocalPrefs);

        setContentView(buildContentView());
        applyStateToViews();

        XposedServiceHelper.registerListener(mServiceListener);
        loadInstalledAppsAsync();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mExecutor.shutdownNow();
    }

    private View buildContentView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        int pad = dp(14);
        root.setPadding(pad, pad, pad, pad);

        // 1. 状态横幅
        mStatusView = new TextView(this);
        mStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mStatusView.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.bottomMargin = dp(10);
        mStatusView.setLayoutParams(statusLp);
        updateStatusBanner("等待连接 LSPosed 服务（请确认已在 LSPosed 中启用本模块）", false);
        root.addView(mStatusView);

        // 2. 全局开关区域
        mSwitchEnabled = createSwitchRow(root, "启用解锁旋转", "对非排除应用强制忽略竖屏方向锁定");
        mSwitchEnabled.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (mSuppressSwitchCallback) return;
            mModuleEnabled = isChecked;
            persistPreferences();
        });

        mSwitchExcludeHome = createSwitchRow(root, "自动排除默认桌面", "动态识别 Home 桌面，保留系统原生桌面旋转开关");
        mSwitchExcludeHome.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (mSuppressSwitchCallback) return;
            mExcludeHome = isChecked;
            persistPreferences();
        });

        // 3. 搜索框
        mSearchInput = new EditText(this);
        mSearchInput.setHint("搜索应用名称或包名...");
        mSearchInput.setSingleLine(true);
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = dp(6);
        mSearchInput.setLayoutParams(searchLp);
        mSearchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                mSearchQuery = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                rebuildFilteredList();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        root.addView(mSearchInput);

        // 4. 过滤操作行（显示系统应用 + 恢复默认）
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionLp.topMargin = dp(4);
        actionLp.bottomMargin = dp(4);
        actionRow.setLayoutParams(actionLp);

        mCheckShowSystem = new CheckBox(this);
        mCheckShowSystem.setText("显示系统应用");
        mCheckShowSystem.setOnCheckedChangeListener((buttonView, isChecked) -> {
            mShowSystemApps = isChecked;
            rebuildFilteredList();
        });
        LinearLayout.LayoutParams checkLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mCheckShowSystem.setLayoutParams(checkLp);
        actionRow.addView(mCheckShowSystem);

        Button resetBtn = new Button(this);
        resetBtn.setText("恢复默认");
        resetBtn.setOnClickListener(v -> {
            mExcludedPackages.clear();
            mExcludedPackages.addAll(DEFAULT_EXCLUDED_PACKAGES);
            persistPreferences();
            rebuildFilteredList();
            Toast.makeText(this, "已恢复默认排除列表", Toast.LENGTH_SHORT).show();
        });
        actionRow.addView(resetBtn);
        root.addView(actionRow);

        // 5. 统计提示
        mSummaryView = new TextView(this);
        mSummaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mSummaryView.setAlpha(0.75f);
        LinearLayout.LayoutParams summaryLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        summaryLp.bottomMargin = dp(6);
        mSummaryView.setLayoutParams(summaryLp);
        root.addView(mSummaryView);

        // 6. 应用列表
        ListView listView = new ListView(this);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        listView.setLayoutParams(listLp);
        mAdapter = new AppListAdapter();
        listView.setAdapter(mAdapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            AppItem item = mFilteredApps.get(position);
            if (mExcludedPackages.contains(item.packageName)) {
                mExcludedPackages.remove(item.packageName);
            } else {
                mExcludedPackages.add(item.packageName);
            }
            persistPreferences();
            updateSummary();
            mAdapter.notifyDataSetChanged();
        });
        root.addView(listView);

        return root;
    }

    private Switch createSwitchRow(LinearLayout parent, String title, String subtitle) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textsLp.rightMargin = dp(8);
        texts.setLayoutParams(textsLp);

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        texts.addView(titleView);

        TextView subView = new TextView(this);
        subView.setText(subtitle);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subView.setAlpha(0.75f);
        texts.addView(subView);

        Switch sw = new Switch(this);
        row.addView(texts);
        row.addView(sw);
        parent.addView(row);
        return sw;
    }

    private void updateStatusBanner(String text, boolean active) {
        if (mStatusView == null) return;
        mStatusView.setText(text);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(active ? Color.argb(38, 46, 160, 67) : Color.argb(38, 217, 119, 6));
        mStatusView.setBackground(bg);
    }

    private void loadFromPrefs(SharedPreferences prefs) {
        mModuleEnabled = prefs.getBoolean(KEY_MODULE_ENABLED, true);
        mExcludeHome = prefs.getBoolean(KEY_EXCLUDE_HOME, true);
        mExcludedPackages.clear();
        if (prefs.contains(KEY_EXCLUDED_PACKAGES)) {
            Set<String> saved = prefs.getStringSet(KEY_EXCLUDED_PACKAGES, null);
            if (saved != null) {
                mExcludedPackages.addAll(saved);
            }
        } else {
            mExcludedPackages.addAll(DEFAULT_EXCLUDED_PACKAGES);
        }
    }

    private void syncWithRemotePreferences(SharedPreferences remote) {
        try {
            if (remote.contains(KEY_EXCLUDED_PACKAGES) || remote.contains(KEY_MODULE_ENABLED)) {
                loadFromPrefs(remote);
                writeToPrefs(mLocalPrefs);
                applyStateToViews();
                rebuildFilteredList();
            } else {
                writeToPrefs(remote);
            }
        } catch (Throwable ignored) {
        }
    }

    private void persistPreferences() {
        writeToPrefs(mLocalPrefs);
        SharedPreferences remote = mRemotePrefs;
        if (remote != null) {
            try {
                writeToPrefs(remote);
            } catch (Throwable ignored) {
            }
        }
    }

    private void writeToPrefs(SharedPreferences prefs) {
        prefs.edit()
                .putBoolean(KEY_MODULE_ENABLED, mModuleEnabled)
                .putBoolean(KEY_EXCLUDE_HOME, mExcludeHome)
                .putStringSet(KEY_EXCLUDED_PACKAGES, new HashSet<>(mExcludedPackages))
                .apply();
    }

    private void applyStateToViews() {
        mSuppressSwitchCallback = true;
        if (mSwitchEnabled != null) {
            mSwitchEnabled.setChecked(mModuleEnabled);
        }
        if (mSwitchExcludeHome != null) {
            mSwitchExcludeHome.setChecked(mExcludeHome);
        }
        mSuppressSwitchCallback = false;
        updateSummary();
    }

    private void updateSummary() {
        if (mSummaryView != null) {
            mSummaryView.setText("勾选下方应用即可加入排除列表（保持原方向策略）· 当前已排除 "
                    + mExcludedPackages.size() + " 个应用");
        }
    }

    private void loadInstalledAppsAsync() {
        mExecutor.execute(() -> {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> apps = pm.getInstalledApplications(PackageManager.GET_META_DATA);
            List<AppItem> loaded = new ArrayList<>(apps.size());
            for (ApplicationInfo ai : apps) {
                boolean isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                CharSequence labelCs = ai.loadLabel(pm);
                String label = TextUtils.isEmpty(labelCs) ? ai.packageName : labelCs.toString();
                Drawable icon;
                try {
                    icon = ai.loadIcon(pm);
                } catch (Throwable ignored) {
                    icon = null;
                }
                loaded.add(new AppItem(label, ai.packageName, icon, isSystem));
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                mAllApps.clear();
                mAllApps.addAll(loaded);
                rebuildFilteredList();
            });
        });
    }

    private void rebuildFilteredList() {
        mFilteredApps.clear();
        for (AppItem item : mAllApps) {
            boolean isExcluded = mExcludedPackages.contains(item.packageName);
            if (!mShowSystemApps && item.isSystem && !isExcluded) {
                continue;
            }
            if (!mSearchQuery.isEmpty()) {
                String labelLower = item.label.toLowerCase(Locale.ROOT);
                String pkgLower = item.packageName.toLowerCase(Locale.ROOT);
                if (!labelLower.contains(mSearchQuery) && !pkgLower.contains(mSearchQuery)) {
                    continue;
                }
            }
            mFilteredApps.add(item);
        }

        Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(mFilteredApps, (a, b) -> {
            boolean aEx = mExcludedPackages.contains(a.packageName);
            boolean bEx = mExcludedPackages.contains(b.packageName);
            if (aEx != bEx) {
                return aEx ? -1 : 1;
            }
            int cmp = collator.compare(a.label, b.label);
            return cmp != 0 ? cmp : a.packageName.compareTo(b.packageName);
        });

        updateSummary();
        if (mAdapter != null) {
            mAdapter.notifyDataSetChanged();
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private static final class AppItem {
        final String label;
        final String packageName;
        final Drawable icon;
        final boolean isSystem;

        AppItem(String label, String packageName, Drawable icon, boolean isSystem) {
            this.label = label;
            this.packageName = packageName;
            this.icon = icon;
            this.isSystem = isSystem;
        }
    }

    private final class AppListAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return mFilteredApps.size();
        }

        @Override
        public Object getItem(int position) {
            return mFilteredApps.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder holder;
            if (convertView == null) {
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(4), dp(8), dp(4), dp(8));

                ImageView iconView = new ImageView(MainActivity.this);
                int iconSize = dp(38);
                LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconSize, iconSize);
                iconLp.rightMargin = dp(12);
                iconView.setLayoutParams(iconLp);

                LinearLayout texts = new LinearLayout(MainActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                textsLp.rightMargin = dp(8);
                texts.setLayoutParams(textsLp);

                TextView labelView = new TextView(MainActivity.this);
                labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                labelView.setSingleLine(true);
                labelView.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(labelView);

                TextView pkgView = new TextView(MainActivity.this);
                pkgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                pkgView.setAlpha(0.68f);
                pkgView.setSingleLine(true);
                pkgView.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(pkgView);

                CheckBox checkBox = new CheckBox(MainActivity.this);
                checkBox.setClickable(false);
                checkBox.setFocusable(false);

                row.addView(iconView);
                row.addView(texts);
                row.addView(checkBox);

                holder = new ViewHolder(iconView, labelView, pkgView, checkBox);
                row.setTag(holder);
                convertView = row;
            } else {
                holder = (ViewHolder) convertView.getTag();
            }

            AppItem item = mFilteredApps.get(position);
            holder.iconView.setImageDrawable(item.icon);
            holder.labelView.setText(item.isSystem ? item.label + " [系统]" : item.label);
            holder.pkgView.setText(item.packageName);
            holder.checkBox.setChecked(mExcludedPackages.contains(item.packageName));
            return convertView;
        }
    }

    private static final class ViewHolder {
        final ImageView iconView;
        final TextView labelView;
        final TextView pkgView;
        final CheckBox checkBox;

        ViewHolder(ImageView iconView, TextView labelView, TextView pkgView, CheckBox checkBox) {
            this.iconView = iconView;
            this.labelView = labelView;
            this.pkgView = pkgView;
            this.checkBox = checkBox;
        }
    }
}
