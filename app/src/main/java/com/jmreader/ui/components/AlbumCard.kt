package com.jmreader.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import com.jmreader.ui.navigation.CoverSource
import com.jmreader.ui.navigation.LocalCoverClicks
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.data.JmRepository
import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.theme.pressMotion
import com.jmreader.ui.theme.IosFillGray
import com.jmreader.ui.theme.IosLabelPrimary

import coil.compose.AsyncImage
import coil.request.ImageRequest
import android.graphics.drawable.BitmapDrawable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.theme.IosBlue
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AlbumCard(
    repo: JmRepository,
    album: AlbumBrief,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    badge: String? = null,
    topBadge: String? = null,
    onVisible: (() -> Unit)? = null,
    compact: Boolean = false,
) {
    if (onVisible != null) {
        LaunchedEffect(album.id) { onVisible() }
    }
    val context = LocalContext.current
    val covers = LocalAppContainer.current.favoriteCovers
    val index by covers.index.collectAsState()
    val coverUrl = repo.coverUrl(album.id, tall = true)
    val compare = index.entries.isNotEmpty() && album.id !in index.entries
    val coverRequest = remember(context, coverUrl, compare) {
        ImageRequest.Builder(context).data(coverUrl).allowHardware(!compare).build()
    }
    var bitmap by remember(coverRequest) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var suspected by remember(album.id, index.uid, compare) { mutableStateOf<String?>(null) }
    LaunchedEffect(bitmap, index, album) {
        suspected = if (compare) {
            covers.match(index, album.id, bitmap, album.name, listOf(album.author))
        } else null
    }
    val coverShape = RoundedCornerShape(10.dp)
    val session = repo.auth.accountSession
    val source = remember(coverRequest, session) { CoverSource(coverUrl, session) }
    val clicks = LocalCoverClicks.current
    val open = { clicks.dispatch(source, onClick) }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale = animateFloatAsState(
        if (pressed) 0.96f else 1f,
        animationSpec = pressMotion(pressed),
        label = "coverPress",
    )
    val clickModifier = if (onLongClick != null) {
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .combinedClickable(interactionSource = interaction, indication = null, onClick = open, onLongClick = onLongClick)
    } else {
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(interactionSource = interaction, indication = null, onClick = open)
    }

    Column(
        modifier = Modifier.graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
        }.then(clickModifier),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(3f / 4f)
                .onGloballyPositioned { source.coordinates = it }
                .shadow(2.dp, coverShape, clip = false)
                .clip(coverShape)
                .background(IosFillGray)
                .border(0.5.dp, Color(0x16000000), coverShape),
        ) {
            AsyncImage(
                model = coverRequest,
                onSuccess = { result ->
                    source.bitmap = (result.result.drawable as? BitmapDrawable)?.bitmap
                    if (compare) bitmap = (result.result.drawable as? BitmapDrawable)?.bitmap
                },
                contentDescription = album.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )

            if (!topBadge.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xA6000000))
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = topBadge,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                    )
                }
            }

            if (!badge.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color(0xBF000000)),
                            ),
                        )
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = badge,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (suspected != null) {
            Text("疑似已收藏", color = IosBlue, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        }
        Text(
            text = album.name,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = IosLabelPrimary,
            lineHeight = 16.sp,
            maxLines = if (compact) 1 else 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp, start = 1.dp, end = 1.dp),
        )
    }
}
