package com.jmreader.ui.reader

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Android 10+ MediaStore 写入与发布操作抽象，便于 JVM 单元测试覆盖失败/取消/发布失败清理。 */
internal interface MediaStoreSaveOps<U> {
    fun createPendingEntry(displayName: String): U?
    fun openOutputStream(uri: U): OutputStream?
    fun publishEntry(uri: U): Boolean
    fun deleteEntry(uri: U)
}

internal const val MAX_UNIQUE_TARGET_ATTEMPTS: Int = 100

/** Android 9 及以下文件系统临时文件保存抽象，便于 JVM 单元测试覆盖中断、并发冲突与清理。 */
internal interface LegacyFileSaveOps {
    fun createTempFile(displayName: String): File
    fun openTempOutputStream(tempFile: File): OutputStream
    fun reserveUniqueTarget(displayName: String): File
    fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean
    fun notifyGallery(targetFile: File): Boolean
}

internal suspend fun <U> saveViaMediaStore(
    displayName: String,
    compress: (OutputStream) -> Boolean,
    ops: MediaStoreSaveOps<U>,
): Result<Unit> {
    var createdUri: U? = null
    var published = false
    return try {
        currentCoroutineContext().ensureActive()
        val uri = ops.createPendingEntry(displayName)
            ?: return Result.failure(IllegalStateException("無法建立相冊項目"))
        createdUri = uri

        currentCoroutineContext().ensureActive()
        val stream = ops.openOutputStream(uri)
            ?: throw IllegalStateException("無法開啟寫入流")

        stream.use { out ->
            currentCoroutineContext().ensureActive()
            if (!compress(out)) {
                throw IllegalStateException("圖片寫入失敗")
            }
            out.flush()
        }

        // 流已成功写完并关闭；再次确认未取消后再发布
        currentCoroutineContext().ensureActive()
        if (!ops.publishEntry(uri)) {
            throw IllegalStateException("發布相冊項目失敗")
        }
        published = true
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    } finally {
        if (!published && createdUri != null) {
            runCatching { ops.deleteEntry(createdUri) }
        }
    }
}

internal suspend fun saveViaLegacyFile(
    displayName: String,
    compress: (OutputStream) -> Boolean,
    ops: LegacyFileSaveOps,
): Result<Unit> {
    var tempFile: File? = null
    var reservedTarget: File? = null
    var published = false
    return try {
        currentCoroutineContext().ensureActive()
        val tmp = ops.createTempFile(displayName)
        tempFile = tmp

        currentCoroutineContext().ensureActive()
        ops.openTempOutputStream(tmp).use { out ->
            currentCoroutineContext().ensureActive()
            if (!compress(out)) {
                throw IllegalStateException("圖片寫入失敗")
            }
            out.flush()
        }

        // 临时文件已成功写完并关闭；仅通过原子独占创建预留目标文件，确保归属权后再替换
        currentCoroutineContext().ensureActive()
        val target = ops.reserveUniqueTarget(displayName)
        reservedTarget = target

        currentCoroutineContext().ensureActive()
        if (!ops.replaceReservedTarget(tmp, target)) {
            throw IllegalStateException("發布相冊檔案失敗")
        }
        // renameTo 成功时 tmp 已不存在；若走回退复制路径，这里清理 tmp
        runCatching { if (tmp.exists()) tmp.delete() }
        tempFile = null

        currentCoroutineContext().ensureActive()
        if (!ops.notifyGallery(target)) {
            throw IllegalStateException("註冊相冊項目失敗")
        }
        published = true
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    } finally {
        if (!published) {
            tempFile?.let { runCatching { it.delete() } }
            reservedTarget?.let { runCatching { it.delete() } }
        }
    }
}

/**
 * 以原子獨佔建立方式（預設 [File.createNewFile]）預留不重複的目標檔名，
 * 衝突時在 [maxAttempts] 次內遞增後綴重試，避免並發保存覆蓋或誤刪他人檔案。
 */
internal fun reserveUniqueGalleryFile(
    dir: File,
    displayName: String,
    maxAttempts: Int = MAX_UNIQUE_TARGET_ATTEMPTS,
    tryCreate: (File) -> Boolean = { it.createNewFile() },
): File {
    require(maxAttempts > 0) { "重試次數上限無效" }
    val dot = displayName.lastIndexOf('.')
    val base = if (dot > 0) displayName.substring(0, dot) else displayName
    val ext = if (dot > 0) displayName.substring(dot) else ""
    for (index in 0 until maxAttempts) {
        val candidateName = if (index == 0) displayName else "${base}_$index$ext"
        val candidate = File(dir, candidateName)
        if (tryCreate(candidate)) {
            return candidate
        }
    }
    throw IllegalStateException("無法建立不重複的相冊檔案（已重試 $maxAttempts 次）")
}

/**
 * 替換已透過原子獨佔建立取得的佔位檔：優先同目錄原子 `renameTo`；
 * 若底層檔案系統不允許覆蓋已存在檔案（如 Windows NTFS 或部分 FUSE），
 * 保留佔位檔不刪除並直接覆寫內容，維持獨佔歸屬。
 */
internal fun replaceReservedGalleryFile(tempFile: File, reservedTarget: File): Boolean {
    if (tempFile.renameTo(reservedTarget)) {
        return true
    }
    return try {
        tempFile.inputStream().use { input ->
            FileOutputStream(reservedTarget, false).use { output ->
                input.copyTo(output)
                output.flush()
            }
        }
        true
    } catch (_: Throwable) {
        false
    }
}

/**
 * 把已还原（分条顺序正确）的整页位图写进系统相册。
 *
 * - Android 10+：写 `Pictures/JMReader`，用 `IS_PENDING` 隔离未完成内容；仅在压缩返回 `true`、
 *   流写完并关闭且未取消时才发布，并检查发布结果；失败或取消时清理本次创建的条目。
 * - Android 9 及以下：先写同目录唯一临时文件，仅在压缩返回 `true`、流关闭且未取消时
 *   移动到不存在的目标文件名并注册到 MediaStore；失败或取消时仅清理本次创建的临时/新文件。
 */
internal suspend fun savePageToGallery(
    context: Context,
    bitmap: Bitmap,
    cid: Long,
    page: Int,
): Result<Unit> = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val name = "JM_${cid}_p$page.png"
    val compress: (OutputStream) -> Boolean = { out ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        saveViaMediaStore(
            displayName = name,
            compress = compress,
            ops = object : MediaStoreSaveOps<Uri> {
                override fun createPendingEntry(displayName: String): Uri? {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(
                            MediaStore.Images.Media.RELATIVE_PATH,
                            "${Environment.DIRECTORY_PICTURES}/JMReader",
                        )
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    return resolver.insert(collection, values)
                }

                override fun openOutputStream(uri: Uri): OutputStream? = resolver.openOutputStream(uri)

                override fun publishEntry(uri: Uri): Boolean {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    return resolver.update(uri, values, null, null) > 0
                }

                override fun deleteEntry(uri: Uri) {
                    resolver.delete(uri, null, null)
                }
            },
        )
    } else {
        @Suppress("DEPRECATION")
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "JMReader",
        )
        saveViaLegacyFile(
            displayName = name,
            compress = compress,
            ops = object : LegacyFileSaveOps {
                override fun createTempFile(displayName: String): File {
                    if (!dir.exists() && !dir.mkdirs()) {
                        error("無法建立相冊目錄")
                    }
                    return File.createTempFile(".jm_${cid}_p${page}_", ".tmp", dir)
                }

                override fun openTempOutputStream(tempFile: File): OutputStream = FileOutputStream(tempFile)

                override fun reserveUniqueTarget(displayName: String): File =
                    reserveUniqueGalleryFile(dir, displayName)

                override fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean =
                    replaceReservedGalleryFile(tempFile, reservedTarget)

                @Suppress("DEPRECATION")
                override fun notifyGallery(targetFile: File): Boolean {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, targetFile.name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.DATA, targetFile.absolutePath)
                        put(MediaStore.Images.Media.SIZE, targetFile.length())
                    }
                    return resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) != null
                }
            },
        )
    }
}

/** Android 7–9 写入公共相册前等待权限结果。页面销毁时调用方作用域负责取消。 */
@androidx.compose.runtime.Composable
internal fun rememberGallerySaver(): suspend (Bitmap, Long, Int) -> Result<Unit> {
    val context = androidx.compose.ui.platform.LocalContext.current
    val pending = androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<kotlinx.coroutines.CompletableDeferred<Boolean>?>(null)
    }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted -> pending.value?.complete(granted); pending.value = null }
    return save@{ bitmap, cid, page ->
        val permission = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT < 29 && context.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            val result = pending.value ?: kotlinx.coroutines.CompletableDeferred<Boolean>().also {
                pending.value = it
                launcher.launch(permission)
            }
            if (!result.await()) return@save Result.failure(SecurityException("未授予相冊寫入權限"))
        }
        savePageToGallery(context, bitmap, cid, page)
    }
}
