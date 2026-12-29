package com.jmreader.ui.discover

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import com.jmreader.data.model.userMessage
import com.jmreader.ui.components.ErrorState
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

    var error by remember(state) { mutableStateOf<String?>(null) }
    var retry by remember(state) { mutableIntStateOf(0) }
    LaunchedEffect(isActive, retry) {
        if (!isActive) return@LaunchedEffect
        val stale = RefreshPolicy.isStale(
            state.loadedAt,
            System.currentTimeMillis(),
            RefreshPolicy.ListTtlMs,
        )
        if (blocks.isNotEmpty() && !stale && retry == 0) {
            loading = false
            return@LaunchedEffect
        }
        error = null
        loading = blocks.isEmpty()
        try {
            runCatchingCancellable { repo.categories() }.onSuccess {
                blocks = it.blocks
                state.loadedAt = System.currentTimeMillis()
            }.onFailure { error = it.userMessage() }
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
        if (error != null || blocks.isEmpty()) {
            item { ErrorState(error ?: "暫無標籤", Modifier.fillMaxWidth()) { retry++ } }
        }
        itemsIndexed(items = blocks, key = { i, block -> "$i:${block.title}" }) { _, block ->
            TagGroupCard(block.title, block.content, IosLabelPrimary, Modifier.fillMaxWidth(), onSearchTag)
        }
    }
}
