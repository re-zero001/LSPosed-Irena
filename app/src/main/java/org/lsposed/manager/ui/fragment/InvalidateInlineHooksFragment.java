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

package org.lsposed.manager.ui.fragment;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.SearchView;
import androidx.core.view.MenuProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.lsposed.manager.R;
import org.lsposed.manager.adapters.InvalidateInlineHooksAdapter;
import org.lsposed.manager.databinding.FragmentAppListBinding;

import rikka.recyclerview.RecyclerViewKt;

public class InvalidateInlineHooksFragment extends BaseFragment implements MenuProvider {
    public SearchView searchView;
    public FragmentAppListBinding binding;
    private InvalidateInlineHooksAdapter adapter;
    private SearchView.OnQueryTextListener searchListener;

    private final RecyclerView.AdapterDataObserver observer = new RecyclerView.AdapterDataObserver() {
        @Override
        public void onChanged() {
            if (binding != null && adapter != null) {
                binding.swipeRefreshLayout.setRefreshing(!adapter.isLoaded());
            }
        }
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        binding = FragmentAppListBinding.inflate(inflater, container, false);
        binding.appBar.setLiftable(true);
        binding.fab.setVisibility(View.GONE);
        adapter = new InvalidateInlineHooksAdapter(this);
        adapter.setHasStableIds(true);
        adapter.registerAdapterDataObserver(observer);
        binding.recyclerView.setAdapter(adapter);
        binding.recyclerView.setHasFixedSize(true);
        binding.recyclerView.setLayoutManager(new LinearLayoutManager(requireActivity()));
        binding.recyclerView.getBorderViewDelegate().setBorderVisibilityChangedListener((top, oldTop, bottom, oldBottom) -> binding.appBar.setLifted(!top));
        RecyclerViewKt.fixEdgeEffect(binding.recyclerView, false, true);
        binding.swipeRefreshLayout.setOnRefreshListener(() -> adapter.refresh(true));
        binding.swipeRefreshLayout.setProgressViewEndTarget(true, binding.swipeRefreshLayout.getProgressViewEndOffset());
        searchListener = adapter.getSearchListener();
        setupToolbar(binding.toolbar, binding.clickView, R.string.settings_invalidate_inline_hooks, R.menu.menu_invalidate_inline_hooks);
        View.OnClickListener listener = v -> {
            if (searchView == null || searchView.isIconified()) {
                binding.recyclerView.smoothScrollToPosition(0);
                binding.appBar.setExpanded(true, true);
            }
        };
        binding.toolbar.setOnClickListener(listener);
        binding.clickView.setOnClickListener(listener);
        return binding.getRoot();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (adapter != null) {
            adapter.refresh();
        }
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        if (adapter != null) {
            adapter.unregisterAdapterDataObserver(observer);
        }
        binding = null;
    }

    @Override
    public void onPrepareMenu(@NonNull Menu menu) {
        searchView = (SearchView) menu.findItem(R.id.menu_search).getActionView();
        searchView.setOnQueryTextListener(searchListener);
        searchView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                binding.appBar.setExpanded(false, true);
                binding.recyclerView.setNestedScrollingEnabled(false);
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                binding.recyclerView.setNestedScrollingEnabled(true);
            }
        });
        searchView.findViewById(androidx.appcompat.R.id.search_edit_frame).setLayoutDirection(View.LAYOUT_DIRECTION_INHERIT);
        adapter.onPrepareOptionsMenu(menu);
    }

    @Override
    public void onCreateMenu(@NonNull Menu menu, @NonNull MenuInflater menuInflater) {

    }

    @Override
    public boolean onMenuItemSelected(@NonNull MenuItem item) {
        return adapter.onOptionsItemSelected(item);
    }

    public void setLoadingSubtitle() {
        if (binding == null) return;
        binding.toolbar.setSubtitle(R.string.loading);
        binding.toolbarLayout.setSubtitle(binding.toolbar.getSubtitle());
    }

    public void setEnabledCount(int count) {
        if (binding == null) return;
        var subtitle = getResources().getQuantityString(R.plurals.apps_enabled_count, count, count);
        binding.toolbar.setSubtitle(subtitle);
        binding.toolbarLayout.setSubtitle(subtitle);
    }
}
