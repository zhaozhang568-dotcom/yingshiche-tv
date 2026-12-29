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
 * Node 项目入口（部署本地弹幕等）：填项目目录/入口文件 + 端口，
 * 用包内 Node 运行时以服务模式常驻运行；就绪后壳子弹幕地址为空时
 * 自动填 http://127.0.0.1:<端口>。
 */
object YscNodeProject {
    private const val TASK_ID = "ysc-node-project"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var job: Job? = null
    @Volatile private var runningPort: Int = 0
    @Volatile private var lastError: String = ""

    @JvmStatic
    fun statusText(): String = when {
        job?.isActive == true && runningPort > 0 -> "运行中 · 端口 $runningPort"
        job?.isActive == true -> "启动中"
        lastError.isNotEmpty() -> "未运行"
        else -> "部署本地弹幕"
    }

    @JvmStatic
    fun start(context: Context, path: String, port: Int, onStatus: (String) -> Unit) {
        val app = context.applicationContext
        scope.launch {
            try {
                runCatching { NodeProjectRuntime.get().stop(TASK_ID) }
                job?.cancel()
                val target = File(path.trim())
                val (dir, entry) = resolveEntry(target)
                    ?: throw IllegalArgumentException(
                        "找不到 Node 项目入口：请填项目目录（含 index.js）或入口 js 文件路径")
                lastError = ""
                runningPort = 0
                onStatus("Node 项目启动中：${entry.name}，端口 $port…")
                job = scope.launch {
                    try {
                        val result = NodeProjectRuntime.get().execute(
                            app,
                            RuntimeRequest(
                                taskId = TASK_ID,
                                projectId = "ysc-node-project",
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
                                    runningPort = event.port ?: port
                                    val shell = Hawk.get("danmaku_shell_base", "") ?: ""
                                    if (shell.isBlank()) {
                                        Hawk.put("danmaku_shell_base",
                                            "http://127.0.0.1:$runningPort")
                                        onStatus("Node 项目已启动，端口 $runningPort，壳子弹幕地址已填本机地址。")
                                    } else {
                                        onStatus("Node 项目已启动，端口 $runningPort。壳子弹幕地址填 http://127.0.0.1:$runningPort 即可用。")
                                    }
                                }
                                RuntimeEventKind.ERROR ->
                                    onStatus("Node 项目出错：" + event.message.take(120))
                                else -> {}
                            }
                        }
                        runningPort = 0
                        if (!result.stopped) {
                            lastError = result.error ?: "进程已退出"
                            onStatus("Node 项目已退出：" + lastError.take(120))
                        }
                    } catch (t: Throwable) {
                        runningPort = 0
                        lastError = t.message ?: t.javaClass.simpleName
                        onStatus("Node 项目启动失败：" + lastError.take(120))
                    }
                }
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                onStatus("Node 项目启动失败：" + lastError.take(120))
            }
        }
    }

    @JvmStatic
    fun stop(onStatus: (String) -> Unit) {
        scope.launch {
            val stopped = runCatching { NodeProjectRuntime.get().stop(TASK_ID) }
                .getOrDefault(false)
            job?.cancel()
            job = null
            runningPort = 0
            onStatus(if (stopped) "Node 项目已停止。" else "Node 项目未在运行。")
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
