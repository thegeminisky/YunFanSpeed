package com.yunfan.speed

import android.app.Application

/** 进程入口：日志落盘、延迟缓存、geo 资源释放。 */
class YunFanApp : Application() {
    override fun onCreate() {
        super.onCreate()
        RunLog.bind(this)
        TestRecords.bind(this)
        val pruned = ProxyStore.pruneNonCfOverrides(this)
        if (pruned > 0) RunLog.add("已清理 $pruned 个直连节点的优选覆盖")
        // 首次安装/版本迁移时将「资源更新提示」置为到期一次，完成后回到 168 小时周期
        val flags = getSharedPreferences("app_flags", MODE_PRIVATE)
        if (!flags.getBoolean("notice_reset_201", false)) {
            ProxyStore.setNoticeLast(this, 0L)
            flags.edit().putBoolean("notice_reset_201", true).apply()
        }
        Latency.load(this)
        Latency.autoPick()
        AppUpdate.cleanupStaleApk(this)
        RunLog.add("云帆启动 · Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.MODEL}")
        Thread {
            GeoAssets.ensure(this)
        }.start()
    }
}
