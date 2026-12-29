package com.feiplay.nativeui

import android.content.Context
import com.github.tvbox.osc.mobile.node.projects.api.NodeProjectRuntime
import com.github.tvbox.osc.mobile.node.projects.api.RuntimeEventKind
import com.github.tvbox.osc.mobile.node.projects.api.RuntimeRequest
import com.orhanobut.hawk.Hawk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Node 项目入口（部署本地弹幕等）：开放四个项目槽位，各自填项目
 * 目录/入口文件 + 独立端口，互不影响地启动/停止，用包内 Node
 * 运行时以服务模式常驻运行。项目 1 就绪后壳子弹幕地址为空时
 * 自动填 http://127.0.0.1:<端口>，其余项目只提示填法不覆盖。
 */
object YscNodeProject {
    const val SLOT_COUNT = 4
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Slot {
        @Volatile var job: Job? = null
        @Volatile var runningPort: Int = 0
        @Volatile var requestedPort: Int = 0
        @Volatile var lastError: String = ""
    }

    private val slots = Array(SLOT_COUNT) { Slot() }

    // 项目 1 沿用旧 taskId，升级后能停掉旧版残留任务口径一致。
    private fun taskId(slot: Int): String =
        if (slot == 0) "ysc-node-project" else "ysc-node-project-${slot + 1}"

    @JvmStatic
    fun defaultPort(slot: Int): Int = 9321 + slot.coerceIn(0, SLOT_COUNT - 1)

    @JvmStatic
    fun isRunning(slot: Int): Boolean =
        slot in 0 until SLOT_COUNT && slots[slot].job?.isActive == true

    @JvmStatic
    fun runningCount(): Int = slots.count { it.job?.isActive == true }

    /** 某个槽位的状态文案，设置行副标题用。 */
    @JvmStatic
    fun statusText(slot: Int): String {
        if (slot !in 0 until SLOT_COUNT) return "未运行"
        val s = slots[slot]
        return when {
            s.job?.isActive == true && s.runningPort > 0 -> "运行中 · 端口 ${s.runningPort}"
            s.job?.isActive == true -> "启动中 · 端口 ${s.requestedPort}"
            s.lastError.isNotEmpty() -> "未运行"
            slot == 0 -> "部署本地弹幕"
            else -> "未运行"
        }
    }

    /** 四个项目汇总状态，兼容旧调用。 */
    @JvmStatic
    fun statusText(): String {
        val running = slots.withIndex()
            .filter { it.value.job?.isActive == true }
        if (running.isEmpty()) return "部署本地弹幕等 · 可开 $SLOT_COUNT 个"
        val ports = running.joinToString("、") {
            val p = if (it.value.runningPort > 0) it.value.runningPort
            else it.value.requestedPort
            "项目${it.index + 1}:$p"
        }
        return "运行中 ${running.size}/$SLOT_COUNT · $ports"
    }

    @JvmStatic
    fun start(context: Context, path: String, port: Int, onStatus: (String) -> Unit) =
        start(context, 0, path, port, onStatus)

    @JvmStatic
    fun start(
        context: Context,
        slot: Int,
        path: String,
        port: Int,
        onStatus: (String) -> Unit,
    ) {
        if (slot !in 0 until SLOT_COUNT) {
            onStatus("Node 项目编号不对，只能开 $SLOT_COUNT 个。")
            return
        }
        val app = context.applicationContext
        val label = "Node 项目 ${slot + 1}"
        scope.launch {
            try {
                // 端口独立：别的槽位正占用同一端口时不抢，先提示换端口。
                val clash = slots.withIndex().firstOrNull { (i, s) ->
                    i != slot && s.job?.isActive == true &&
                        (s.runningPort == port || s.requestedPort == port)
                }
                if (clash != null) {
                    onStatus("$label 端口 $port 已被 Node 项目 ${clash.index + 1} 占用，换个端口再启动。")
                    return@launch
                }
                val state = slots[slot]
                runCatching { NodeProjectRuntime.get().stop(taskId(slot)) }
                state.job?.cancel()
                val target = File(path.trim())
                val (dir, entry) = resolveEntry(target)
                    ?: throw IllegalArgumentException(
                        "找不到 Node 项目入口：请填项目目录（含 index.js）或入口 js 文件路径")
                state.lastError = ""
                state.runningPort = 0
                state.requestedPort = port
                onStatus("$label 启动中：${entry.name}，端口 $port…")
                state.job = scope.launch {
                    try {
                        val result = NodeProjectRuntime.get().execute(
                            app,
                            RuntimeRequest(
                                taskId = taskId(slot),
                                projectId = taskId(slot),
                                workingDirectory = dir.absolutePath,
                                executable = "node",
                                arguments = listOf(entry.absolutePath),
                                environment = mapOf("PORT" to port.toString()),
                                serviceMode = true,
                                expectedPort = port,
                                startupTimeoutMs = 60_000,
                                operation = "run",
                                projectDirectory = dir.absolutePath,
                            )
                        ) { event ->
                            when (event.kind) {
                                RuntimeEventKind.READY -> {
                                    state.runningPort = event.port ?: port
                                    val shell = Hawk.get("danmaku_shell_base", "") ?: ""
                                    if (slot == 0 && shell.isBlank()) {
                                        Hawk.put("danmaku_shell_base",
                                            "http://127.0.0.1:${state.runningPort}")
                                        onStatus("$label 已启动，端口 ${state.runningPort}，壳子弹幕地址已填本机地址。")
                                    } else {
                                        onStatus("$label 已启动，端口 ${state.runningPort}，本机地址 http://127.0.0.1:${state.runningPort}。")
                                    }
                                }
                                RuntimeEventKind.ERROR ->
                                    onStatus("$label 出错：" + event.message.take(120))
                                else -> {}
                            }
                        }
                        state.runningPort = 0
                        if (!result.stopped) {
                            state.lastError = result.error ?: "进程已退出"
                            onStatus("$label 已退出：" + state.lastError.take(120))
                        }
                    } catch (t: Throwable) {
                        state.runningPort = 0
                        state.lastError = t.message ?: t.javaClass.simpleName
                        onStatus("$label 启动失败：" + state.lastError.take(120))
                    }
                }
            } catch (t: Throwable) {
                slots[slot].lastError = t.message ?: t.javaClass.simpleName
                onStatus("$label 启动失败：" + slots[slot].lastError.take(120))
            }
        }
    }

    @JvmStatic
    fun stop(onStatus: (String) -> Unit) = stop(0, onStatus)

    @JvmStatic
    fun stop(slot: Int, onStatus: (String) -> Unit) {
        if (slot !in 0 until SLOT_COUNT) {
            onStatus("Node 项目编号不对，只能开 $SLOT_COUNT 个。")
            return
        }
        val label = "Node 项目 ${slot + 1}"
        scope.launch {
            val stopped = runCatching { NodeProjectRuntime.get().stop(taskId(slot)) }
                .getOrDefault(false)
            val state = slots[slot]
            state.job?.cancel()
            state.job = null
            state.runningPort = 0
            state.requestedPort = 0
            onStatus(if (stopped) "$label 已停止。" else "$label 未在运行。")
        }
    }

    private fun resolveEntry(target: File): Pair<File, File>? {
        if (target.isFile && target.name.lowercase().endsWith(".js")) {
            return (target.parentFile ?: return null) to target
        }
        if (!target.isDirectory) return null
        for (name in listOf("index.js", "main.js", "app.js", "server.js")) {
            val f = File(target, name)
            if (f.isFile) return target to f
        }
        // package.json 的 main 字段
        val pkg = File(target, "package.json")
        if (pkg.isFile) {
            runCatching {
                val main = org.json.JSONObject(pkg.readText()).optString("main", "")
                if (main.isNotBlank()) {
                    val f = File(target, main)
                    if (f.isFile) return target to f
                }
            }
        }
        return null
    }
}
