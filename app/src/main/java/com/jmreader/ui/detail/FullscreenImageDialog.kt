package com.jmreader.ui.detail

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.theme.MotionEaseOut
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.BoxScope
import com.jmreader.ui.reader.rememberGallerySaver

/** 共用窗口、飞入飞出、保存和工具栏。调用方保留图片加载、缩放和分页状态。 */
@Composable
internal fun FullscreenImageDialog(
    motion: ViewerMotion,
    requestDismiss: () -> Unit,
    title: String,
    fileId: Long,
    pageNumber: Int,
    saveBitmap: Bitmap?,
    flightBitmap: Bitmap?,
    origin: ViewerOrigin?,
    cornerRadiusDp: Float,
    thumbnail: Bitmap? = null,
    content: @Composable BoxScope.((Bitmap, Int) -> Unit) -> Unit,
) {
    val saveWithPermission = rememberGallerySaver()
    val toast = rememberToaster()
    val scope = rememberCoroutineScope()

    fun save(bitmap: Bitmap, page: Int) {
        scope.launch {
            val result = saveWithPermission(bitmap, fileId, page)
            toast(
                result.fold(
                    onSuccess = {
                        if (page == 0) "已保存封面到相冊 Pictures/JMReader" else "已保存到相冊 Pictures/JMReader"
                    },
                    onFailure = { "保存失敗：${it.message ?: "未知錯誤"}" },
                ),
            )
        }
    }

    Dialog(
        onDismissRequest = requestDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        ConfigureEdgeToEdgeDialogWindow()
        LaunchedEffect(motion) { motion.open() }
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind { drawRect(Color.Black.copy(alpha = motion.progress)) },
        ) {
            if (motion.showingImage) {
                content(::save)
            } else {
                FlyingViewerImage(
                    bitmap = flightBitmap,
                    thumbnail = thumbnail,
                    origin = origin,
                    motion = motion,
                    cornerRadiusDp = cornerRadiusDp,
                )
            }

            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .graphicsLayer {
                        val p = motion.progress
                        alpha = ((p - 0.35f) / 0.65f).coerceIn(0f, 1f)
                        translationY = -(1f - p) * 24f
                    }
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .clip(CircleShape)
                    .background(Color(0xCC1C1C1E))
                    .border(0.5.dp, Color.White.copy(alpha = 0.20f), CircleShape)
                    .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                AnimatedVisibility(
                    visible = saveBitmap != null,
                    enter = fadeIn(tween(160, easing = MotionEaseOut)),
                    exit = ExitTransition.None,
                ) {
                    val bmp = saveBitmap ?: return@AnimatedVisibility
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0x330A84FF))
                            .clickable { save(bmp, pageNumber) }
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = "保存",
                            color = Color(0xFF0A84FF),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                IconButton(onClick = requestDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "關閉", tint = Color.White)
                }
            }
        }
    }
}
