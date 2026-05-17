/*
 * This file is part of LSPosed.
 *
 * LSPosed is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * LSPosed is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with LSPosed.  If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2026 LSPosed Contributors
 */

package org.lsposed.manager.adapters;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.text.TextUtils;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.Filter;
import android.widget.Filterable;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.widget.SearchView;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.checkbox.MaterialCheckBox;

import org.lsposed.manager.App;
import org.lsposed.manager.BuildConfig;
import org.lsposed.manager.ConfigManager;
import org.lsposed.manager.R;
import org.lsposed.manager.databinding.ItemModuleBinding;
import org.lsposed.manager.ui.fragment.InvalidateInlineHooksFragment;
import org.lsposed.manager.ui.widget.EmptyStateRecyclerView;
import org.lsposed.manager.util.GlideApp;
import org.lsposed.manager.util.ModuleUtil;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

public class InvalidateInlineHooksAdapter extends EmptyStateRecyclerView.EmptyStateAdapter<InvalidateInlineHooksAdapter.ViewHolder> implements Filterable {
    private final Activity activity;
    private final InvalidateInlineHooksFragment fragment;
    private final PackageManager pm;
    private final SharedPreferences preferences;

    private Set<String> checkedPackages = new HashSet<>();
    private List<AppInfo> searchList = new ArrayList<>();
    private List<AppInfo> showList = new ArrayList<>();
    private boolean isLoaded = false;
    private final AtomicInteger refreshGeneration = new AtomicInteger();
    private volatile int filterGeneration = 0;

    public InvalidateInlineHooksAdapter(InvalidateInlineHooksFragment fragment) {
        this.fragment = fragment;
        activity = fragment.requireActivity();
        pm = activity.getPackageManager();
        preferences = App.getPreferences();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(ItemModuleBinding.inflate(activity.getLayoutInflater(), parent, false));
    }

    @Override
    public void onViewRecycled(@NonNull ViewHolder holder) {
        holder.checkbox.setOnCheckedChangeListener(null);
        super.onViewRecycled(holder);
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        var appInfo = showList.get(position);
        boolean system = appInfo.packageName.equals("system");
        int userId = appInfo.packageInfo.applicationInfo.uid / App.PER_USER_RANGE;
        holder.appName.setText(system ? activity.getString(R.string.android_framework) : appInfo.label);
        GlideApp.with(holder.appIcon).load(appInfo.packageInfo).into(holder.appIcon);
        holder.appPackageName.setText(appInfo.packageName);
        holder.appPackageName.setVisibility(View.VISIBLE);
        if (system) {
            holder.appVersionName.setVisibility(View.GONE);
        } else {
            holder.appVersionName.setText(activity.getString(R.string.app_version, appInfo.packageInfo.versionName));
            holder.appVersionName.setVisibility(View.VISIBLE);
        }
        holder.hint.setVisibility(View.GONE);
        holder.checkbox.setOnCheckedChangeListener(null);
        holder.checkbox.setChecked(checkedPackages.contains(appInfo.packageName));
        holder.checkbox.setOnCheckedChangeListener((buttonView, isChecked) -> onCheckedChange(buttonView, isChecked, appInfo));
        holder.itemView.setOnClickListener(v -> holder.checkbox.toggle());
        holder.itemView.setOnLongClickListener(v -> {
            var intent = AppHelper.getSettingsIntent(appInfo.packageName, userId);
            if (intent != null) {
                ConfigManager.startActivityAsUserWithFeature(intent, userId);
                return true;
            }
            return false;
        });
    }

    @Override
    public long getItemId(int position) {
        return showList.get(position).packageName.hashCode();
    }

    @Override
    public int getItemCount() {
        return showList.size();
    }

    @Override
    public boolean isLoaded() {
        return isLoaded;
    }

    public void refresh() {
        refresh(false);
    }

    public void refresh(boolean force) {
        var generation = refreshGeneration.incrementAndGet();
        filterGeneration = generation;
        fragment.setLoadingSubtitle();
        setLoaded(null, false);
        fragment.runAsync(() -> {
            var tmpCheckedPackages = new HashSet<>(ConfigManager.getInvalidateInlineHooksApps());
            var appMap = new HashMap<String, PackageInfo>();
            for (var info : AppHelper.getAppList(force)) {
                if (info.packageName.equals("system") ||
                        info.packageName.equals(BuildConfig.APPLICATION_ID) ||
                        shouldHideApp(info, tmpCheckedPackages)) {
                    continue;
                }
                appMap.putIfAbsent(info.packageName, info);
            }
            var tmpList = appMap.values().parallelStream()
                    .map(info -> {
                        var appInfo = new AppInfo();
                        appInfo.packageInfo = info;
                        appInfo.packageName = info.packageName;
                        appInfo.label = AppHelper.getAppLabel(info, pm);
                        return appInfo;
                    })
                    .sorted(sortApps(tmpCheckedPackages))
                    .collect(Collectors.toList());
            fragment.runOnUiThread(() -> {
                if (generation != refreshGeneration.get()) return;
                checkedPackages = tmpCheckedPackages;
                searchList = tmpList;
                filterGeneration = generation;
                fragment.setEnabledCount(checkedPackages.size());
                var query = fragment.searchView != null ? fragment.searchView.getQuery().toString() : "";
                getFilter().filter(query);
            });
        });
    }

    private boolean shouldHideApp(PackageInfo info, Set<String> checkedPackages) {
        if (checkedPackages.contains(info.packageName)) {
            return false;
        }
        if (preferences.getBoolean("filter_modules", true) &&
                ModuleUtil.getInstance().getModule(info.packageName, info.applicationInfo.uid / App.PER_USER_RANGE) != null) {
            return true;
        }
        if (preferences.getBoolean("filter_games", true)) {
            if (info.applicationInfo.category == ApplicationInfo.CATEGORY_GAME) {
                return true;
            }
            //noinspection deprecation
            if ((info.applicationInfo.flags & ApplicationInfo.FLAG_IS_GAME) != 0) {
                return true;
            }
        }
        return preferences.getBoolean("filter_system_apps", true) &&
                (info.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
    }

    private Comparator<AppInfo> sortApps(Set<String> checkedPackages) {
        var comparator = AppHelper.getAppListComparator(preferences.getInt("list_sort", 0), pm);
        return (a, b) -> {
            boolean aChecked = checkedPackages.contains(a.packageName);
            boolean bChecked = checkedPackages.contains(b.packageName);
            if (aChecked != bChecked) {
                return aChecked ? -1 : 1;
            }
            return comparator.compare(a.packageInfo, b.packageInfo);
        };
    }

    protected void onCheckedChange(CompoundButton buttonView, boolean isChecked, AppInfo appInfo) {
        if (!ConfigManager.setInvalidateInlineHooks(appInfo.packageName, isChecked)) {
            fragment.showHint(R.string.failed_to_save_invalidate_inline_hooks_list, true);
            buttonView.setOnCheckedChangeListener(null);
            buttonView.setChecked(!isChecked);
            buttonView.setOnCheckedChangeListener((view, checked) -> onCheckedChange(view, checked, appInfo));
            return;
        }
        if (isChecked) {
            checkedPackages.add(appInfo.packageName);
        } else {
            checkedPackages.remove(appInfo.packageName);
        }
        fragment.setEnabledCount(checkedPackages.size());
    }

    public boolean onOptionsItemSelected(MenuItem item) {
        int itemId = item.getItemId();
        if (itemId == R.id.item_filter_system) {
            item.setChecked(!item.isChecked());
            preferences.edit().putBoolean("filter_system_apps", item.isChecked()).apply();
        } else if (itemId == R.id.item_filter_games) {
            item.setChecked(!item.isChecked());
            preferences.edit().putBoolean("filter_games", item.isChecked()).apply();
        } else if (itemId == R.id.item_filter_modules) {
            item.setChecked(!item.isChecked());
            preferences.edit().putBoolean("filter_modules", item.isChecked()).apply();
        } else if (!AppHelper.onOptionsItemSelected(item, preferences)) {
            return false;
        }
        refresh();
        return true;
    }

    public void onPrepareOptionsMenu(@NonNull Menu menu) {
        menu.findItem(R.id.item_filter_system).setChecked(preferences.getBoolean("filter_system_apps", true));
        menu.findItem(R.id.item_filter_games).setChecked(preferences.getBoolean("filter_games", true));
        menu.findItem(R.id.item_filter_modules).setChecked(preferences.getBoolean("filter_modules", true));
        switch (preferences.getInt("list_sort", 0)) {
            case 7 -> {
                menu.findItem(R.id.item_sort_by_update_time).setChecked(true);
                menu.findItem(R.id.reverse).setChecked(true);
            }
            case 6 -> menu.findItem(R.id.item_sort_by_update_time).setChecked(true);
            case 5 -> {
                menu.findItem(R.id.item_sort_by_install_time).setChecked(true);
                menu.findItem(R.id.reverse).setChecked(true);
            }
            case 4 -> menu.findItem(R.id.item_sort_by_install_time).setChecked(true);
            case 3 -> {
                menu.findItem(R.id.item_sort_by_package_name).setChecked(true);
                menu.findItem(R.id.reverse).setChecked(true);
            }
            case 2 -> menu.findItem(R.id.item_sort_by_package_name).setChecked(true);
            case 1 -> {
                menu.findItem(R.id.item_sort_by_name).setChecked(true);
                menu.findItem(R.id.reverse).setChecked(true);
            }
            default -> menu.findItem(R.id.item_sort_by_name).setChecked(true);
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    private void setLoaded(List<AppInfo> list, boolean loaded) {
        fragment.runOnUiThread(() -> {
            if (list != null) showList = list;
            isLoaded = loaded;
            notifyDataSetChanged();
        });
    }

    @Override
    public Filter getFilter() {
        return new ApplicationFilter();
    }

    public SearchView.OnQueryTextListener getSearchListener() {
        return new SearchView.OnQueryTextListener() {
            @Override
            public boolean onQueryTextSubmit(String query) {
                getFilter().filter(query);
                return true;
            }

            @Override
            public boolean onQueryTextChange(String query) {
                getFilter().filter(query);
                return true;
            }
        };
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {
        ConstraintLayout root;
        ImageView appIcon;
        TextView appName;
        TextView appPackageName;
        TextView appVersionName;
        TextView hint;
        MaterialCheckBox checkbox;

        ViewHolder(ItemModuleBinding binding) {
            super(binding.getRoot());
            root = binding.itemRoot;
            appIcon = binding.appIcon;
            appName = binding.appName;
            appPackageName = binding.appPackageName;
            appVersionName = binding.appVersionName;
            checkbox = binding.checkbox;
            hint = binding.hint;
            checkbox.setVisibility(View.VISIBLE);
        }
    }

    public static class AppInfo {
        public PackageInfo packageInfo;
        public String packageName;
        public CharSequence label = null;
    }

    private class ApplicationFilter extends Filter {
        private class ApplicationFilterResults {
            private final int generation;
            private final List<AppInfo> apps;

            private ApplicationFilterResults(int generation, List<AppInfo> apps) {
                this.generation = generation;
                this.apps = apps;
            }
        }

        private boolean lowercaseContains(CharSequence s, String filter) {
            return !TextUtils.isEmpty(s) && s.toString().toLowerCase(Locale.ROOT).contains(filter);
        }

        @Override
        protected FilterResults performFiltering(CharSequence constraint) {
            var filterResults = new FilterResults();
            var filtered = new ArrayList<AppInfo>();
            var filter = (constraint == null ? "" : constraint.toString()).toLowerCase(Locale.ROOT);
            var generation = filterGeneration;
            for (var info : searchList) {
                if (lowercaseContains(info.label, filter) || lowercaseContains(info.packageName, filter)) {
                    filtered.add(info);
                }
            }
            filterResults.values = new ApplicationFilterResults(generation, filtered);
            filterResults.count = filtered.size();
            return filterResults;
        }

        @Override
        protected void publishResults(CharSequence constraint, FilterResults results) {
            var filtered = (ApplicationFilterResults) results.values;
            if (filtered.generation != filterGeneration) return;
            setLoaded(filtered.apps, true);
        }
    }
}
