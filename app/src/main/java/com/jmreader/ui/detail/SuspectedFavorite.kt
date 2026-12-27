package com.jmreader.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.jmreader.data.JmRepository
import com.jmreader.data.local.CoverIndex
import com.jmreader.data.model.AlbumDetail
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosBlueSoft
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosFillGray
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.IosLabelSecondary

@Composable
internal fun SuspectedFavorite(
    repo: JmRepository,
    album: AlbumDetail,
    index: CoverIndex,
    onOpenAlbum: ((Long) -> Unit)?,
    onHide: () -> Unit,
) {
    val covers = LocalAppContainer.current.favoriteCovers
    var match by remember(album.id, index.uid) { mutableStateOf<String?>(null) }
    LaunchedEffect(album.id, index) {
        match = covers.match(index, album.id.toString(), title = album.name, authors = album.author, tryDiskCache = true)
    }
    val id = match ?: return
    val favorite = index.entries[id] ?: return
    val hasTitle = favorite.name.isNotBlank()
    val title = if (hasTitle) favorite.name else "JM${favorite.id}"
    val meta = buildList {
        if (hasTitle) add("JM${favorite.id}")
        if (favorite.author.isNotBlank()) add(favorite.author.trim())
    }.joinToString(" · ")
    val favoriteId = favorite.id.toLongOrNull()
    val openFavorite = if (favoriteId != null && onOpenAlbum != null) {
        { onOpenAlbum(favoriteId) }
    } else null

    val cardShape = RoundedCornerShape(14.dp)
    val coverShape = RoundedCornerShape(8.dp)
    val openModifier = if (openFavorite != null) {
        Modifier.clickable(onClickLabel = "查看收藏版本", onClick = openFavorite)
    } else Modifier

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(IosCardWhite)
            .border(0.5.dp, IosHairline, cardShape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(IosBlueSoft)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Star,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = IosBlue,
                )
                Text(
                    text = "疑似已收藏",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = IosBlue,
                )
            }
            Text(
                text = "隱藏此版本",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = IosLabelSecondary,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClickLabel = "隱藏此版本", onClick = onHide)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 12.dp),
            thickness = 0.5.dp,
            color = IosHairline,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(openModifier)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AsyncImage(
                model = repo.coverUrl(favorite.id, tall = true),
                contentDescription = "已收藏版本的封面",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(width = 45.dp, height = 60.dp)
                    .clip(coverShape)
                    .background(IosFillGray)
                    .border(0.5.dp, IosHairline, coverShape),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = IosLabelPrimary,
                    lineHeight = 19.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta,
                        fontSize = 12.sp,
                        color = IosLabelSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (openFavorite != null) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = IosLabelSecondary,
                )
            }
        }
    }
}
