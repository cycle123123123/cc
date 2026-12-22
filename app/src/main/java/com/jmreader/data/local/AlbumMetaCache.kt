package com.jmreader.data.local

import android.os.Handler
import android.os.Looper

import com.jmreader.data.JmRepository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * 全局的卡片角标缓存（点击量 / 爱心 / 页数 / 是否日文）。
 *
 * 列表接口不返回这些字段，只有 `/album` 有；由 [AlbumMetaScheduler] 按当前真实可见视口
 * 调度请求（并发上限 2、容量上限 500、失败指数退避冷却、无等待协程堆积）。
 * 回调统一投递到主线程执行，订阅方按失效信号读取最新值。
 */
object AlbumMetaCache {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scheduler = AlbumMetaScheduler(
        scope = scope,
        postNotification = { task ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                task.run()
            } else {
                mainHandler.post(task)
            }
        },
    )

    operator fun get(albumId: String): AlbumMeta? = scheduler[albumId]

    /** 创建一个绑定到某个列表/区块视口的消费者。离开组合时必须调用 [dispose]。 */
    internal fun newConsumer(repo: JmRepository): AlbumMetaScheduler.MetaConsumer =
        scheduler.newConsumer { aid -> repo.album(aid) }

    /** 订阅单个作品的角标失效通知（不触发网络请求），回调在主线程执行；返回取消订阅函数。 */
    fun observe(albumId: String, onInvalidated: () -> Unit): () -> Unit =
        scheduler.subscribe(albumId, onInvalidated)
}
