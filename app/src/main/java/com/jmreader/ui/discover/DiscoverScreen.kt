package com.jmreader.ui.discover

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.data.JmRepository
import com.jmreader.ui.components.IosSegmentedControl
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosGroupedBg
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.MotionEaseOut
@Composable
fun DiscoverScreen(
    repo: JmRepository,
    state: DiscoverState,
    onOpen: (Long) -> Unit,
    onSearchTag: (String) -> Unit,
    isSelected: Boolean,
    onBack: (() -> Unit)? = null,
) {
    var tab by state.tabIndex

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IosGroupedBg)
            .statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = IosBlue,
                        )
                    }
                }
                Text(
                    text = "發現",
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    color = IosLabelPrimary,
                    letterSpacing = (-0.5).sp,
                )
            }
            Spacer(Modifier.height(8.dp))
            IosSegmentedControl(
                items = listOf("分類", "標籤", "每週必看", "推薦", "排行"),
                selectedIndex = tab,
                onSelect = { tab = it },
            )
        }

        Crossfade(
            targetState = tab,
            animationSpec = tween(150, easing = MotionEaseOut),
            label = "discoverTab",
        ) { current ->
            val isActive = isSelected && current == tab
            when (current) {
                0 -> CategoryTab(repo, state.category, onOpen, isActive)
                1 -> TagTab(repo, state.tag, onSearchTag, isActive)
                2 -> WeekTab(repo, state.week, onOpen, isActive)
                4 -> RankingTab(repo, state.ranking, onOpen, isActive)
                else -> RecommendTab(repo, state.recommend, onOpen, isActive)
            }
        }
    }
}
