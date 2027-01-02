package com.github.tvbox.osc.mobile.node

import android.content.Context
import com.github.tvbox.osc.util.HawkConfig
import com.orhanobut.hawk.Hawk
import kotlinx.coroutines.runBlocking

/** Java 侧阻塞入口：加载 Node 接口（index.js.md5）并合并站点。 */
object YscNodeBridge {
    /** 当前启动步骤（下载/启动/获取配置），Java 侧轮询转发到首页状态行。 */
    @JvmStatic
    fun currentStep(): String = NodeJsSpiderService.state.value.step

    private fun isCurrent(url: String): Boolean =
        Hawk.get(HawkConfig.API_URL, "").orEmpty().trim() == url.trim()

    /** 先铺上次成功站点；已切走时绝不把旧猫源站源覆盖到新接口。 */
    @JvmStatic
    fun applyCachedBlocking(context: Context, url: String): Int {
        if (!isCurrent(url)) return 0
        return runBlocking {
            NodeJsApiStore.setActive(url)
            if (!isCurrent(url)) 0
            else NodeJsSpiderService.applyCachedSites(context.applicationContext)
        }
    }

    @JvmStatic
    fun loadBlocking(context: Context, url: String): Int {
        if (!isCurrent(url)) throw IllegalStateException("接口已切换")
        return runBlocking {
            NodeJsApiStore.setActive(url)
            if (!isCurrent(url)) throw IllegalStateException("接口已切换")
            NodeJsSpiderService.fetchAndMergeSites(context.applicationContext, false)
        }
    }

    /** 切接口立即作废旧 Node，不等它启动完。 */
    @JvmStatic
    fun invalidate(url: String) {
        NodeJsSpiderService.invalidate(url)
    }
}
