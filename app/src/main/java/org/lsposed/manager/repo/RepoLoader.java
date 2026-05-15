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
 * Copyright (C) 2020 EdXposed Contributors
 * Copyright (C) 2021 LSPosed Contributors
 */

package org.lsposed.manager.repo;

import android.content.res.Resources;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.gson.ExclusionStrategy;
import com.google.gson.FieldAttributes;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.stream.JsonReader;

import org.lsposed.manager.App;
import org.lsposed.manager.R;
import org.lsposed.manager.repo.model.OnlineModule;
import org.lsposed.manager.repo.model.Release;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class RepoLoader {
    private static RepoLoader instance = null;
    private static final Gson gson = new Gson();
    private static final Gson repoGson = new GsonBuilder()
            .addDeserializationExclusionStrategy(new ExclusionStrategy() {
                @Override
                public boolean shouldSkipField(FieldAttributes f) {
                    String fieldName = f.getName();
                    return "readmeHTML".equals(fieldName)
                            || "descriptionHTML".equals(fieldName)
                            || "releaseAssets".equals(fieldName);
                }

                @Override
                public boolean shouldSkipClass(Class<?> clazz) {
                    return false;
                }
            })
            .create();
    private Map<String, OnlineModule> onlineModules = new HashMap<>();
    private Map<String, ModuleVersion> latestVersion = new ConcurrentHashMap<>();

    public static class ModuleVersion {
        public String versionName;
        public long versionCode;

        private ModuleVersion(long versionCode, String versionName) {
            this.versionName = versionName;
            this.versionCode = versionCode;
        }

        public boolean upgradable(long versionCode, String versionName) {
            return this.versionCode > versionCode || (this.versionCode == versionCode && !versionName.replace(' ', '_').equals(this.versionName));
        }

    }

    private final Path repoFile = Paths.get(App.getInstance().getFilesDir().getAbsolutePath(), "repo.json");
    private final Set<RepoListener> listeners = ConcurrentHashMap.newKeySet();
    private boolean repoLoaded = false;
    private static final String lastSuccessfulRepoUrlKey = "last_successful_repo_url";
    private static final String originRepoUrl = "https://modules.lsposed.org/";
    private static final String edgeOneRepoUrl = "https://modules-edgeone.lsposed.org/";
    private static final String[] repoUrls = new String[]{originRepoUrl, edgeOneRepoUrl};
    private static volatile String repoUrl = originRepoUrl;
    private final Resources resources = App.getInstance().getResources();
    private final String[] channels = resources.getStringArray(R.array.update_channel_values);
    private final Set<String> remoteReleasesLoading = ConcurrentHashMap.newKeySet();

    public boolean isRepoLoaded() {
        return repoLoaded;
    }

    public static synchronized RepoLoader getInstance() {
        if (instance == null) {
            instance = new RepoLoader();
            App.getExecutorService().submit(() -> instance.loadLocalData(true));
        }
        return instance;
    }

    synchronized public void loadRemoteData() {
        if (onlineModules.isEmpty()) {
            repoLoaded = false;
        }
        Throwable lastThrowable = null;
        for (String url : getRepoUrls()) {
            try (var response = App.getOkHttpClient().newCall(new Request.Builder().url(url + "modules.json").build()).execute()) {
                if (!response.isSuccessful()) {
                    throw new IOException("Response not successful: " + response.code());
                }
                ResponseBody body = response.body();
                if (body == null) {
                    throw new IOException("Empty response body");
                }
                Path tempRepoFile = repoFile.resolveSibling(repoFile.getFileName() + ".tmp");
                try {
                    Files.copy(body.byteStream(), tempRepoFile, StandardCopyOption.REPLACE_EXISTING);
                    replaceRepoFile(tempRepoFile);
                    updateRepoUrl(url);
                    loadLocalData(false);
                    return;
                } catch (Throwable t) {
                    try {
                        Files.deleteIfExists(tempRepoFile);
                    } catch (IOException ignored) {
                    }
                    throw t;
                }
            } catch (Throwable e) {
                Log.e(App.TAG, "Failed to load repo from " + url, e);
                lastThrowable = e;
            }
        }
        if (lastThrowable != null) {
            for (RepoListener listener : listeners) {
                listener.onThrowable(lastThrowable);
            }
        }
    }

    private void replaceRepoFile(Path tempRepoFile) throws IOException {
        try {
            Files.move(tempRepoFile, repoFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tempRepoFile, repoFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private List<String> getRepoUrls() {
        var preferredUrl = App.getPreferences().getString(lastSuccessfulRepoUrlKey, repoUrl);
        var allUrls = Arrays.asList(repoUrls);
        var urls = new LinkedHashSet<String>();
        if (allUrls.contains(preferredUrl)) {
            urls.add(preferredUrl);
        } else {
            Log.i(App.TAG, "Preferred repo URL " + preferredUrl + " is deprecated, switching to defaults");
            urls.add(originRepoUrl);
        }
        urls.addAll(allUrls);
        return new ArrayList<>(urls);
    }

    private void updateRepoUrl(String url) {
        repoUrl = url;
        App.getPreferences().edit().putString(lastSuccessfulRepoUrlKey, url).apply();
    }

    synchronized public void loadLocalData(boolean updateRemoteRepo) {
        boolean loaded = false;
        if (onlineModules.isEmpty()) {
            repoLoaded = false;
        }
        try {
            if (Files.notExists(repoFile)) {
                loadRemoteData();
                updateRemoteRepo = false;
            }
            Map<String, OnlineModule> modules = new HashMap<>();
            Map<String, ModuleVersion> versions = new ConcurrentHashMap<>();
            var channel = App.getPreferences().getString("update_channel", channels[0]);
            try (var reader = new JsonReader(new InputStreamReader(Files.newInputStream(repoFile), StandardCharsets.UTF_8))) {
                reader.beginArray();
                while (reader.hasNext()) {
                    OnlineModule onlineModule = repoGson.fromJson(reader, OnlineModule.class);
                    modules.put(onlineModule.getName(), onlineModule);
                    collectLatestVersion(versions, onlineModule, channel);
                }
                reader.endArray();
            }
            onlineModules = modules;
            latestVersion = versions;
            loaded = true;
        } catch (Throwable t) {
            Log.e(App.TAG, Log.getStackTraceString(t));
            for (RepoListener listener : listeners) {
                listener.onThrowable(t);
            }
        } finally {
            repoLoaded = loaded || !onlineModules.isEmpty();
            for (RepoListener listener : listeners) {
                listener.onRepoLoaded();
            }
            if (updateRemoteRepo) loadRemoteData();
        }
    }

    synchronized private void updateLatestVersion(Collection<OnlineModule> onlineModules, String channel) {
        repoLoaded = false;
        Map<String, ModuleVersion> versions = new ConcurrentHashMap<>();
        for (var module : onlineModules) {
            collectLatestVersion(versions, module, channel);
        }
        latestVersion = versions;
        repoLoaded = true;
        for (RepoListener listener : listeners) {
            listener.onRepoLoaded();
        }
    }

    private void collectLatestVersion(Map<String, ModuleVersion> versions, OnlineModule module, String channel) {
        String release = module.getLatestRelease();
        if (channel.equals(channels[1]) && module.getLatestBetaRelease() != null && !module.getLatestBetaRelease().isEmpty()) {
            release = module.getLatestBetaRelease();
        } else if (channel.equals(channels[2])) {
            if (module.getLatestSnapshotRelease() != null && !module.getLatestSnapshotRelease().isEmpty())
                release = module.getLatestSnapshotRelease();
            else if (module.getLatestBetaRelease() != null && !module.getLatestBetaRelease().isEmpty())
                release = module.getLatestBetaRelease();
        }
        if (release == null || release.isEmpty()) return;
        var splits = release.split("-", 2);
        if (splits.length < 2) return;
        long verCode;
        String verName;
        try {
            verCode = Long.parseLong(splits[0]);
            verName = splits[1];
        } catch (NumberFormatException ignored) {
            return;
        }
        String pkgName = module.getName();
        versions.put(pkgName, new ModuleVersion(verCode, verName));
    }

    public void updateLatestVersion(String channel) {
        if (repoLoaded)
            updateLatestVersion(onlineModules.values(), channel);
    }

    @Nullable
    public ModuleVersion getModuleLatestVersion(String packageName) {
        return repoLoaded ? latestVersion.getOrDefault(packageName, null) : null;
    }

    @Nullable
    public List<Release> getReleases(String packageName) {
        var channel = App.getPreferences().getString("update_channel", channels[0]);
        List<Release> releases = new ArrayList<>();
        if (repoLoaded) {
            var module = onlineModules.get(packageName);
            if (module != null) {
                releases = module.getReleases();
                if (!module.releasesLoaded) {
                    if (channel.equals(channels[1]) && !(module.getBetaReleases() != null && module.getBetaReleases().isEmpty())) {
                        releases = module.getBetaReleases();
                    } else if (channel.equals(channels[2]))
                        if (!(module.getSnapshotReleases() != null && module.getSnapshotReleases().isEmpty()))
                            releases = module.getSnapshotReleases();
                        else if (!(module.getBetaReleases() != null && module.getBetaReleases().isEmpty()))
                            releases = module.getBetaReleases();
                }
            }
        }
        return releases;
    }

    @Nullable
    public String getLatestReleaseTime(String packageName, String channel) {
        String releaseTime = null;
        if (repoLoaded) {
            var module = onlineModules.get(packageName);
            if (module != null) {
                releaseTime = module.getLatestReleaseTime();
                if (channel.equals(channels[1]) && module.getLatestBetaReleaseTime() != null) {
                    releaseTime = module.getLatestBetaReleaseTime();
                } else if (channel.equals(channels[2]))
                    if (module.getLatestSnapshotReleaseTime() != null)
                        releaseTime = module.getLatestSnapshotReleaseTime();
                    else if (module.getLatestBetaReleaseTime() != null)
                        releaseTime = module.getLatestBetaReleaseTime();
            }
        }
        return releaseTime;
    }

    public void loadRemoteReleases(String packageName) {
        if (packageName == null) return;
        if (!remoteReleasesLoading.add(packageName)) return;
        loadRemoteReleases(packageName, getRepoUrls(), 0, null);
    }

    private void loadRemoteReleases(String packageName, List<String> urls, int index, @Nullable IOException lastException) {
        if (index >= urls.size()) {
            remoteReleasesLoading.remove(packageName);
            var exception = lastException == null ? new IOException("Failed to fetch module details") : lastException;
            for (RepoListener listener : listeners) {
                listener.onThrowable(exception);
            }
            return;
        }
        String url = urls.get(index);
        App.getOkHttpClient().newCall(new Request.Builder().url(String.format(url + "module/%s.json", packageName)).build()).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                Log.e(App.TAG, "Failed to fetch module info from " + url, e);
                loadRemoteReleases(packageName, urls, index + 1, e);
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                IOException retryException = null;
                try (response) {
                    if (!response.isSuccessful()) {
                        retryException = new IOException("Response not successful: " + response.code());
                    } else {
                        ResponseBody body = response.body();
                        if (body == null) {
                            retryException = new IOException("Empty response body");
                        } else {
                            try (var reader = new InputStreamReader(body.byteStream(), StandardCharsets.UTF_8)) {
                                OnlineModule module = gson.fromJson(reader, OnlineModule.class);
                                module.releasesLoaded = true;
                                onlineModules.replace(packageName, module);
                                updateRepoUrl(url);
                                remoteReleasesLoading.remove(packageName);
                                for (RepoListener listener : listeners) {
                                    listener.onModuleReleasesLoaded(module);
                                }
                                return;
                            }
                        }
                    }
                } catch (IOException e) {
                    retryException = e;
                } catch (Throwable t) {
                    Log.e(App.TAG, Log.getStackTraceString(t));
                    remoteReleasesLoading.remove(packageName);
                    for (RepoListener listener : listeners) {
                        listener.onThrowable(t);
                    }
                    return;
                }
                Log.w(App.TAG, "Failed to fetch module details from " + call.request().url() + ": " + retryException.getMessage());
                loadRemoteReleases(packageName, urls, index + 1, retryException);
            }
        });
    }

    public void addListener(RepoListener listener) {
        listeners.add(listener);
    }

    public void removeListener(RepoListener listener) {
        listeners.remove(listener);
    }

    @Nullable
    public OnlineModule getOnlineModule(String packageName) {
        return repoLoaded && packageName != null ? onlineModules.get(packageName) : null;
    }

    @Nullable
    public Collection<OnlineModule> getOnlineModules() {
        return repoLoaded ? onlineModules.values() : null;
    }

    public interface RepoListener {
        default void onRepoLoaded() {
        }

        default void onModuleReleasesLoaded(OnlineModule module) {
        }

        default void onThrowable(Throwable t) {
            Log.e(App.TAG, "load repo failed", t);
        }
    }
}
