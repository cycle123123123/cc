package com.jmreader.core

import java.io.File
import java.io.IOException
import java.lang.reflect.Array as JArray
import java.lang.reflect.Method

/**
 * 原子写文件：先写同目录的 `<name>.tmp`，成功后再单次原子替换目标。
 *
 * 进程在写入中途被杀或替换失败时，正式文件要么还是完整旧内容，要么不存在，
 * 不会留下半截文件，也不会先把旧文件挪到 `.bak` 造成正式文件缺失
 * （下载页之前正是这个坑：`length() > 0` 就把半截文件当成已完成）。
 */
object AtomicFile {

    fun writeBytes(target: File, bytes: ByteArray) = write(target) { it.writeBytes(bytes) }

    fun writeText(target: File, text: String) = write(target) { it.writeText(text) }

    /**
     * 清理目录下残留的 `.tmp`。只用于上次进程被杀留下的垃圾；
     * 调用方应保证目录此时没有正在进行的写入（例如下载仓库启动时）。
     */
    fun cleanupTemp(dir: File) {
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(TMP_SUFFIX) }
            .forEach { it.delete() }
    }

    /**
     * 同目录原子发布，不先删除或挪走有效 target。
     * - Android (minSdk 24+) / Linux / macOS：`renameTo` 直接走 POSIX `rename(2)`，原子覆盖同目录目标。
     * - Windows JVM 测试环境：`renameTo` 不允许覆盖已存在目标，仅在 Windows 上通过反射调用
     *   `Files.move(REPLACE_EXISTING, ATOMIC_MOVE)`，避免在 Android 24/25 字节码中直接引用 NIO API。
     */
    internal fun replaceFile(tmp: File, target: File): Boolean {
        if (tmp.renameTo(target)) return true
        if (!IS_WINDOWS) return false
        val move = windowsMove ?: return false
        return runCatching {
            move.moveMethod.invoke(null, move.toPathMethod.invoke(tmp), move.toPathMethod.invoke(target), move.options)
            true
        }.getOrDefault(false)
    }

    /** 供实现与测试复用：把 [block] 写到临时文件，成功后原子替换 [target]。 */
    internal fun write(
        target: File,
        replace: (File, File) -> Boolean = ::replaceFile,
        block: (File) -> Unit,
    ) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + TMP_SUFFIX)
        var published = false
        try {
            block(tmp)
            if (!replace(tmp, target)) {
                throw IOException("rename failed: $tmp -> $target")
            }
            published = true
        } finally {
            if (!published) {
                tmp.delete()
            }
        }
    }

    private const val TMP_SUFFIX = ".tmp"

    private val IS_WINDOWS: Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private val windowsMove: WindowsMove? by lazy {
        runCatching {
            val filesClass = Class.forName("java.nio.file.Files")
            val pathClass = Class.forName("java.nio.file.Path")
            val copyOptionClass = Class.forName("java.nio.file.CopyOption")
            val standardCopyOptionClass = Class.forName("java.nio.file.StandardCopyOption")
            val emptyOptions = JArray.newInstance(copyOptionClass, 0)
            val moveMethod = filesClass.getMethod("move", pathClass, pathClass, emptyOptions.javaClass)
            val toPathMethod = File::class.java.getMethod("toPath")
            val replaceExisting = standardCopyOptionClass.getField("REPLACE_EXISTING").get(null)
            val atomicMove = standardCopyOptionClass.getField("ATOMIC_MOVE").get(null)
            val options = JArray.newInstance(copyOptionClass, 2).apply {
                JArray.set(this, 0, replaceExisting)
                JArray.set(this, 1, atomicMove)
            }
            WindowsMove(moveMethod, toPathMethod, options)
        }.getOrNull()
    }

    private class WindowsMove(
        val moveMethod: Method,
        val toPathMethod: Method,
        val options: Any,
    )
}
