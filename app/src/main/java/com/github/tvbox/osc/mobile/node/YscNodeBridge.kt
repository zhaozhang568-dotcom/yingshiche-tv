package com.github.tvbox.osc.mobile.node

import android.content.Context
import kotlinx.coroutines.runBlocking

/** Java 侧阻塞入口：加载 Node 接口（index.js.md5）并合并站点。 */
object YscNodeBridge {
    /** 当前启动步骤（下载/启动/获取配置），Java 侧轮询转发到首页状态行。 */
    @JvmStatic
    fun currentStep(): String = NodeJsSpiderService.state.value.step

    @JvmStatic
    fun loadBlocking(context: Context, url: String): Int = runBlocking {
        NodeJsApiStore.setActive(url)
        NodeJsSpiderService.fetchAndMergeSites(context.applicationContext, false)
    }
}
