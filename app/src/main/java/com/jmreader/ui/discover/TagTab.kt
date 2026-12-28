package com.jmreader.ui.discover

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

import com.jmreader.core.runCatchingCancellable
import com.jmreader.ui.components.TagGroupCard
import com.jmreader.data.JmRepository
import com.jmreader.ui.common.RefreshPolicy
import com.jmreader.ui.navigation.BottomBarMetrics
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosLabelPrimary
@Composable
internal fun TagTab(repo: JmRepository, state: TagState, onSearchTag: (String) -> Unit, isActive: Boolean) {
    var blocks by state.blocks
    var loading by state.loading

    LaunchedEffect(isActive) {
        if (!isActive) return@LaunchedEffect
        val stale = RefreshPolicy.isStale(
            state.loadedAt,
            System.currentTimeMillis(),
            RefreshPolicy.ListTtlMs,
        )
        if (blocks.isNotEmpty() && !stale) {
            loading = false
            return@LaunchedEffect
        }
        loading = blocks.isEmpty()
        try {
            runCatchingCancellable { repo.categories() }.onSuccess {
                blocks = it.blocks
                state.loadedAt = System.currentTimeMillis()
            }
        } finally {
            loading = false
        }
    }

    if (loading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = IosBlue)
        }
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = BottomBarMetrics.ContentInset),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(items = blocks, key = { it.title }) { block ->
            TagGroupCard(block.title, block.content, IosLabelPrimary, Modifier.fillMaxWidth(), onSearchTag)
        }
    }
}
