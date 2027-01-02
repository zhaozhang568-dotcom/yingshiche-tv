package com.yingshiche.nativeui

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.github.tvbox.osc.mobile.node.projects.api.NodeProjectRuntime
import com.github.tvbox.osc.mobile.node.projects.api.RuntimeEventKind
import com.github.tvbox.osc.mobile.node.projects.api.RuntimeRequest
import com.orhanobut.hawk.Hawk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Node 项目（照手机端项目管理器口径）：导入只登记关联原目录，不复制
 * 项目文件；识别 package.json 的 name/scripts/main 与常见入口，启动
 * 优先 npm start 脚本语义（简单 node 入口直跑），四个槽位各用各的
 * 端口互不影响。项目 1 就绪后壳子弹幕地址为空时自动填本机地址。
 */
object YscNodeProject {
    const val SLOT_COUNT = 4
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 一次识别结果：导入登记与启动共用同一口径。 */
    class ProjectInfo(
        @JvmField val name: String,
        @JvmField val directory: String,
        @JvmField val description: String,
        @JvmField val warning: String,
        val executable: String,
        val arguments: List<String>,
        @JvmField val hasPackageJson: Boolean,
        @JvmField val hasLockfile: Boolean,
        @JvmField val hasDependencies: Boolean = false,
        /** 声明了却没装全的依赖名（node_modules 在但缺包/缺入口也算）。 */
        @JvmField val missingDependencies: List<String> = emptyList(),
        /** 项目认的监听端口环境变量名（如 PORT、DANMU_API_PORT）。 */
        @JvmField val portEnvNames: List<String> = listOf("PORT"),
    )

    /** 运行选项（照手机端五项）：服务模式、异常后自动重启、启动前自动
     *  安装依赖、开软件自启是常驻服务常用项，电视上默认开启（缺依赖
     *  自愈，不用遥控进设置手动装）；npm 兼容模式默认关闭。 */
    class Options(
        @JvmField val serviceMode: Boolean,
        @JvmField val autoRestart: Boolean,
        @JvmField val autoInstall: Boolean,
        @JvmField val autoStart: Boolean,
        @JvmField val ignoreScripts: Boolean,
    )

    private val optionSuffixes = arrayOf(
        "service", "restart", "autoinstall", "autostart", "ignorescripts")
    private val optionDefaults = booleanArrayOf(true, true, true, true, false)

    private fun optionKey(slot: Int, index: Int): String =
        "ysc_node_project${slot + 1}_opt_${optionSuffixes[index]}"

    @JvmStatic
    fun options(slot: Int): Options {
        fun read(index: Int): Boolean {
            if (slot !in 0 until SLOT_COUNT) return optionDefaults[index]
            val v = runCatching { Hawk.get<Any?>(optionKey(slot, index), null) }
                .getOrNull()
            return when (v) {
                is Boolean -> v
                is Number -> v.toInt() != 0
                else -> optionDefaults[index]
            }
        }
        return Options(read(0), read(1), read(2), read(3), read(4))
    }

    /** 开关即存，下次启动生效（开软件自启下次打开软件生效）。 */
    @JvmStatic
    fun setOption(slot: Int, index: Int, value: Boolean) {
        if (slot !in 0 until SLOT_COUNT || index !in optionSuffixes.indices) return
        Hawk.put(optionKey(slot, index), value)
    }

    private class Slot {
        @Volatile var job: Job? = null
        @Volatile var manualStop: Boolean = false
        @Volatile var generation: Int = 0
        @Volatile var runningPort: Int = 0
        @Volatile var requestedPort: Int = 0
        @Volatile var lastError: String = ""
        @Volatile var projectName: String = ""
        val logLines = java.util.ArrayDeque<String>()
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
        val name = s.projectName.ifBlank {
            runCatching { Hawk.get<String>("ysc_node_project${slot + 1}_name", "") }
                .getOrNull().orEmpty()
        }
        return when {
            s.job?.isActive == true && s.runningPort > 0 ->
                "运行中 · 端口 ${s.runningPort}" + if (name.isNotBlank()) " · $name" else ""
            s.job?.isActive == true -> "启动中 · 端口 ${s.requestedPort}"
            s.lastError.isNotEmpty() -> "未运行 · 上次失败"
            name.isNotBlank() -> "已导入 $name · 未运行"
            slot == 0 -> "导入项目部署本地弹幕"
            else -> "未运行"
        }
    }

    /** 四个项目汇总状态，兼容旧调用。 */
    @JvmStatic
    fun statusText(): String {
        val running = slots.withIndex()
            .filter { it.value.job?.isActive == true }
        if (running.isEmpty()) return "导入项目部署本地弹幕等 · 可开 $SLOT_COUNT 个"
        val ports = running.joinToString("、") {
            val p = if (it.value.runningPort > 0) it.value.runningPort
            else it.value.requestedPort
            "项目${it.index + 1}:$p"
        }
        return "运行中 ${running.size}/$SLOT_COUNT · $ports"
    }

    @JvmStatic
    fun lastError(slot: Int): String =
        if (slot in 0 until SLOT_COUNT) slots[slot].lastError else ""

    /** 最近日志（启动/安装输出），设置页查看用。 */
    @JvmStatic
    fun logText(slot: Int): String {
        if (slot !in 0 until SLOT_COUNT) return ""
        val s = slots[slot]
        synchronized(s.logLines) { return s.logLines.joinToString("\n") }
    }

    private fun appendLog(slot: Int, line: String) {
        val clean = line.trim()
        if (clean.isEmpty()) return
        val s = slots[slot]
        synchronized(s.logLines) {
            clean.lineSequence().forEach { s.logLines.addLast(it.take(500)) }
            while (s.logLines.size > 120) s.logLines.removeFirst()
        }
    }

    // ------------------------------------------------------------ 识别

    private fun hasDependencies(dir: File): Boolean {
        val pkg = File(dir, "package.json")
        if (!pkg.isFile || pkg.length() > 2L * 1024 * 1024) return false
        val json = runCatching {
            JSONObject(pkg.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        }.getOrNull() ?: return false
        return (json.optJSONObject("dependencies")?.length() ?: 0) > 0 ||
            (json.optJSONObject("devDependencies")?.length() ?: 0) > 0
    }

    /** 包目录入口是否真在：package.json 在、exports/main 指的文件在。
     *  只看 node_modules 目录在不在会漏掉「目录在、包没拷全」，
     *  启动才报 Cannot find package .../node-fetch/index.js。 */
    private fun packageEntryExists(dir: File): Boolean {
        val pkg = File(dir, "package.json")
        if (!dir.isDirectory) return false
        if (!pkg.isFile) {
            // 本地目录依赖可能没 package.json，有入口文件就算装上了。
            return listOf("index.js", "index.mjs", "index.cjs")
                .any { File(dir, it).isFile }
        }
        val json = runCatching {
            JSONObject(pkg.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        }.getOrNull() ?: return false
        fun entryFile(relative: String): Boolean {
            if (relative.isBlank() || relative.contains('*')) return true
            val clean = relative.removePrefix("./")
            return listOf(clean, "$clean.js", "$clean.mjs", "$clean.cjs",
                "$clean/index.js", "$clean/index.mjs", "$clean/index.cjs")
                .any { File(dir, it).isFile }
        }
        fun exportValue(value: Any?): Boolean? = when (value) {
            is String -> entryFile(value)
            is org.json.JSONArray -> (0 until value.length())
                .any { exportValue(value.opt(it)) == true }
            is JSONObject -> listOf("default", "import", "require", "node")
                .firstNotNullOfOrNull { key ->
                    if (value.has(key)) exportValue(value.opt(key)) else null
                } ?: value.keys().asSequence()
                    .firstNotNullOfOrNull { exportValue(value.opt(it)) }
            else -> null
        }
        val exports = json.opt("exports")
        if (exports != null) {
            val rootExport = when (exports) {
                is JSONObject -> if (exports.has(".")) exports.opt(".")
                    else return exports.keys().asSequence()
                        .filter { it.startsWith("./") }
                        .any { exportValue(exports.opt(it)) == true }
                else -> exports
            }
            return exportValue(rootExport) ?: true
        }
        val main = json.optString("main").takeIf { it.isNotBlank() }
        if (main != null) return entryFile(main)
        return listOf("index.js", "index.mjs", "index.cjs", "index.json")
            .any { File(dir, it).isFile }
    }

    private val packageNamePattern =
        Regex("^(@[A-Za-z0-9][A-Za-z0-9._-]*/)?[A-Za-z0-9_][A-Za-z0-9._-]*$")

    /**
     * 没装全的依赖：package.json 声明的 dependencies 逐个核入口，
     * 再对 package-lock.json 里非 dev、非 optional 的包核目录与
     * package.json（传递依赖缺失也抓得到，如 node-fetch 的子依赖）。
     */
    private fun missingDependencies(root: File): List<String> {
        val missing = linkedSetOf<String>()
        val pkg = File(root, "package.json")
        if (pkg.isFile && pkg.length() <= 2L * 1024 * 1024) {
            val json = runCatching {
                JSONObject(pkg.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
            }.getOrNull()
            val deps = json?.optJSONObject("dependencies")
            deps?.keys()?.forEach { name ->
                if (packageNamePattern.matches(name) &&
                    !packageEntryExists(File(root, "node_modules/$name"))
                ) missing += name
            }
        }
        val lock = File(root, "package-lock.json")
        if (lock.isFile && lock.length() <= 8L * 1024 * 1024) {
            val packages = runCatching {
                JSONObject(lock.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
                    .optJSONObject("packages")
            }.getOrNull()
            packages?.keys()?.forEach { key ->
                if (!key.contains("node_modules/")) return@forEach
                val meta = packages.optJSONObject(key) ?: return@forEach
                if (meta.optBoolean("dev") || meta.optBoolean("optional") ||
                    meta.optBoolean("devOptional") ||
                    meta.optBoolean("inBundle")
                ) {
                    return@forEach
                }
                val dir = File(root, key)
                if (!dir.isDirectory ||
                    (!File(dir, "package.json").isFile &&
                        listOf("index.js", "index.mjs", "index.cjs")
                            .none { File(dir, it).isFile })
                ) {
                    missing += key.substringAfterLast("node_modules/")
                }
            }
        }
        return missing.toList()
    }

    /** 缺依赖摘要文案：缺 node-fetch 等 3 个。 */
    private fun missingSummary(missing: List<String>): String =
        "缺 " + missing.take(4).joinToString("、") +
            if (missing.size > 4) " 等 ${missing.size} 个" else ""

    /** 从 Node 报错里认缺的包名；认不出返回 null。 */
    private fun missingModuleName(text: String): String? {
        if (!text.contains("Cannot find package") &&
            !text.contains("Cannot find module") &&
            !text.contains("ERR_MODULE_NOT_FOUND") &&
            !text.contains("MODULE_NOT_FOUND")
        ) return null
        val quoted = Regex("Cannot find (?:package|module) '([^']+)'")
            .find(text)?.groupValues?.get(1) ?: return "依赖"
        val afterModules = quoted.substringAfterLast("node_modules/", "")
        val path = if (afterModules.isNotEmpty()) afterModules else quoted
        val parts = path.split('/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return "依赖"
        return if (parts[0].startsWith("@") && parts.size > 1) {
            parts[0] + "/" + parts[1]
        } else parts[0]
    }


    /** 是不是监听端口环境变量：代理/数据库等别的端口不能跟着改。 */
    private fun isListenPortEnv(name: String): Boolean {
        if (name == "PORT") return true
        if (!name.endsWith("_PORT")) return false
        val bad = listOf(
            "PROXY", "REDIS", "DATABASE", "_DB_", "MYSQL", "POSTGRES",
            "MONGO", "ELASTIC", "RABBIT", "KAFKA", "SMTP", "MAIL",
            "UPSTREAM", "REMOTE", "TARGET", "ADMIN", "MANAGEMENT",
            "METRICS", "DEBUG",
        )
        return bad.none { name.contains(it) }
    }

    /**
     * 扫项目认的端口环境变量名。不少项目不认通用的 PORT，如弹幕服务
     * 认 DANMU_API_PORT：只传 PORT 时它还去听默认 9321，被别的项目
     * 占着就一直启动不了。只取变量名，绝不读 .env 的值。
     */
    private fun scanPortEnvNames(root: File, entry: File?): List<String> {
        val names = linkedSetOf("PORT")
        val files = linkedSetOf<File>()
        fun add(f: File?) {
            if (f != null && f.isFile && f.length() in 1..512L * 1024) files += f
        }
        add(File(root, "package.json"))
        add(entry)
        listOf(".env.example", ".env.sample",
            "config/.env.example", "config/.env.sample")
            .forEach { add(File(root, it)) }
        listOfNotNull(root, entry?.parentFile).distinct().forEach { dir ->
            dir.listFiles()
                ?.filter { f ->
                    f.isFile && entryExtensions.any { e ->
                        f.name.lowercase().endsWith(e)
                    }
                }
                ?.sortedBy { it.name }?.take(40)?.forEach { add(it) }
        }
        val envDot = Regex("""process\.env\.([A-Z][A-Z0-9_]*PORT)\b""")
        val envBracket =
            Regex("""process\.env\[\s*['"]([A-Z][A-Z0-9_]*PORT)['"]\s*\]""")
        val envDestructure = Regex("""\{([^}]{0,300})\}\s*=\s*process\.env\b""")
        val envAssign = Regex("""(?m)^\s*(?:export\s+)?([A-Z][A-Z0-9_]*PORT)\s*=""")
        val namePattern = Regex("""[A-Z][A-Z0-9_]*PORT\b""")
        for (f in files.take(80)) {
            val text = runCatching { f.readText(Charsets.UTF_8) }
                .getOrNull() ?: continue
            envDot.findAll(text).forEach {
                if (isListenPortEnv(it.groupValues[1])) names += it.groupValues[1]
            }
            envBracket.findAll(text).forEach {
                if (isListenPortEnv(it.groupValues[1])) names += it.groupValues[1]
            }
            envAssign.findAll(text).forEach {
                if (isListenPortEnv(it.groupValues[1])) names += it.groupValues[1]
            }
            envDestructure.findAll(text).forEach { m ->
                namePattern.findAll(m.groupValues[1]).forEach {
                    if (isListenPortEnv(it.value)) names += it.value
                }
            }
        }
        return names.toList()
    }

    /**
     * 选的是项目子目录时认回项目根：所选目录没有 package.json，但上层
     * package.json 的 start/main 入口正指向所选目录里（如弹幕项目根的
     * start 是 node ./danmu_api/server.js，用户选了内层 danmu_api）。
     * 不认回根目录的话依赖、配置、.env 都按子目录找，启动对不上。
     */
    private fun parentProjectRoot(target: File): File? {
        val parent = target.parentFile?.canonicalFile ?: return null
        val pkg = File(parent, "package.json")
        if (!pkg.isFile || pkg.length() > 2L * 1024 * 1024) return null
        val json = runCatching {
            JSONObject(pkg.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        }.getOrNull() ?: return null
        val targetPath = target.canonicalFile.path
        fun inside(entry: File?): Boolean {
            val path = entry?.canonicalFile?.path ?: return false
            return path == targetPath ||
                path.startsWith(targetPath + File.separator)
        }
        val candidates = mutableListOf<File?>()
        json.optString("main").takeIf { it.isNotBlank() }
            ?.let { candidates += resolveMain(parent, it) }
        val start = json.optJSONObject("scripts")
            ?.optString("start").orEmpty()
        if (start.isNotBlank()) {
            tokenizeSimple(start)?.let { args ->
                if (args.size >= 2 && args[0] == "node" &&
                    !args[1].startsWith("-")
                ) candidates += resolveMain(parent, args[1])
            }
            Regex("""[^\s'"]+\.(?:js|mjs|cjs)""").findAll(start).forEach {
                candidates += resolveMain(parent, it.value.removePrefix("./"))
            }
        }
        return if (candidates.any { inside(it) }) parent else null
    }

    private val fallbackEntries = listOf(
        "index.js", "index.mjs", "index.cjs",
        "server.js", "server.mjs", "server.cjs", "app.js",
    )
    private val entryExtensions = listOf(".js", ".mjs", ".cjs")

    /** 手填路径归一：去引号、file://、~/、相对路径按内部存储根、反斜杠。 */
    @JvmStatic
    fun normalizePath(raw: String): String {
        var p = raw.trim()
        if (p.length >= 2 &&
            ((p.first() == '"' && p.last() == '"') ||
                (p.first() == '\'' && p.last() == '\''))
        ) p = p.substring(1, p.length - 1).trim()
        if (p.startsWith("file://", ignoreCase = true)) {
            p = runCatching { Uri.parse(p).path }.getOrNull().orEmpty()
        }
        p = p.replace('\\', '/')
        val root = Environment.getExternalStorageDirectory().absolutePath
        return when {
            p.isEmpty() -> p
            p == "~" -> root
            p.startsWith("~/") -> root + p.substring(1)
            p.startsWith("/") -> p
            else -> "$root/$p"
        }
    }

    private fun resolveWithin(root: File, relative: String): File? {
        if (relative.isBlank() || relative.contains('\u0000')) return null
        if (relative.startsWith("/") || relative.startsWith("\\") ||
            Regex("^[A-Za-z]:").containsMatchIn(relative)
        ) return null
        val candidate = runCatching {
            File(root, relative.replace('\\', '/')).canonicalFile
        }.getOrNull() ?: return null
        val boundary = runCatching { root.canonicalFile }.getOrNull() ?: return null
        return if (candidate.path.startsWith(boundary.path + File.separator)) {
            candidate
        } else null
    }

    private fun resolveMain(root: File, main: String): File? {
        val candidates = listOf(
            main, "$main.js", "$main.mjs", "$main.cjs",
            "$main/index.js", "$main/index.mjs", "$main/index.cjs",
        )
        return candidates.asSequence()
            .mapNotNull { resolveWithin(root, it) }
            .firstOrNull { it.isFile }
    }

    /** 简单命令分词（引号感知）；含 shell 构造返回 null，走 npm 语义。 */
    private fun tokenizeSimple(script: String): List<String>? {
        if (script.any { it in "&|;<>$`(){}*?~\n\r" }) return null
        val args = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var started = false
        var i = 0
        while (i < script.length) {
            val c = script[i]
            when {
                quote != null -> {
                    if (c == quote) quote = null else current.append(c)
                }
                c == '\'' || c == '"' -> { quote = c; started = true }
                c == '\\' && i + 1 < script.length -> {
                    i++; current.append(script[i]); started = true
                }
                c.isWhitespace() -> {
                    if (started) { args += current.toString(); current.setLength(0); started = false }
                }
                else -> { current.append(c); started = true }
            }
            i++
        }
        if (quote != null) return null
        if (started) args += current.toString()
        return args
    }

    /**
     * 识别项目（照手机端）：目录不存在/读不了/入口识别不到都给具体原因，
     * 不再笼统一句「找不到入口」。识别不到入口抛 IllegalArgumentException。
     */
    @JvmStatic
    fun inspect(rawPath: String): ProjectInfo {
        val path = normalizePath(rawPath)
        require(path.isNotEmpty()) { "路径是空的，先导入项目或填写项目目录。" }
        val target = File(path)
        if (!target.exists()) {
            throw IllegalArgumentException(
                "目录不存在或应用读不到：$path。" +
                    "请确认项目已传到电视，并到「存储与缓存」开启文件访问权限。")
        }
        // 直接填入口文件（.js/.mjs/.cjs）：项目根取其所在目录。
        if (target.isFile) {
            require(entryExtensions.any { target.name.lowercase().endsWith(it) }) {
                "填的是文件但不是 Node 入口（.js/.mjs/.cjs）：${target.name}，" +
                    "请填项目目录或入口文件。"
            }
            val dir = target.parentFile
                ?: throw IllegalArgumentException("入口文件没有所在目录：$path")
            // 入口在子目录、package.json 在上层时按项目根目录跑。
            val rootDir = parentProjectRoot(dir) ?: dir
            val missing = missingDependencies(rootDir)
            return ProjectInfo(
                name = rootDir.name.ifBlank { target.name },
                directory = rootDir.absolutePath,
                description = "node ${target.name}",
                warning = if (missing.isEmpty()) "" else
                    "依赖未装全（${missingSummary(missing)}），" +
                        "先点「安装依赖」",
                executable = "node",
                arguments = listOf(target.absolutePath),
                hasPackageJson = File(rootDir, "package.json").isFile,
                hasLockfile = File(rootDir, "package-lock.json").isFile,
                hasDependencies = hasDependencies(rootDir),
                missingDependencies = missing,
                portEnvNames = scanPortEnvNames(rootDir, target),
            )
        }
        require(target.isDirectory) { "填的路径不是目录：$path" }
        require(target.canRead() && target.list() != null) {
            "应用无法直接读取所选目录：$path。" +
                "请到「存储与缓存」开启文件访问权限后重试。"
        }
        val selected = target.canonicalFile
        // 选了子目录（如内层 danmu_api）时认回带 package.json 的项目根。
        val root = if (File(selected, "package.json").isFile) selected
            else parentProjectRoot(selected) ?: selected
        val pkgFile = File(root, "package.json")
        var name = root.name.ifBlank { "未命名项目" }
        var scripts = emptyMap<String, String>()
        var main: String? = null
        var hasDeps = false
        val warnings = mutableListOf<String>()
        if (pkgFile.isFile) {
            require(pkgFile.length() <= 2L * 1024 * 1024) {
                "package.json 超过 2 MB，无法安全读取。"
            }
            val json = try {
                JSONObject(
                    pkgFile.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
            } catch (e: Exception) {
                throw IllegalArgumentException(
                    "package.json 解析失败：${e.message}，修复后再导入/启动。")
            }
            json.optString("name").takeIf { it.isNotBlank() }?.let { name = it }
            main = json.optString("main").takeIf { it.isNotBlank() }
            scripts = json.optJSONObject("scripts")?.let { obj ->
                obj.keys().asSequence()
                    .mapNotNull { k -> obj.optString(k).takeIf { it.isNotBlank() }?.let { k to it } }
                    .toMap()
            } ?: emptyMap()
            hasDeps = (json.optJSONObject("dependencies")?.length() ?: 0) > 0 ||
                (json.optJSONObject("devDependencies")?.length() ?: 0) > 0
        }
        val missing = missingDependencies(root)
        if (root != selected) {
            warnings += "所选是子目录，已按项目根目录识别：${root.absolutePath}"
        }
        if (missing.isNotEmpty()) {
            warnings += "依赖未装全（${missingSummary(missing)}），" +
                "先点「安装依赖」"
        } else if (hasDeps && !File(root, "node_modules").isDirectory) {
            warnings += "依赖未安装（没有 node_modules），启动报缺模块时先点「安装依赖」"
        }
        val warning = warnings.joinToString("；")
        val hasLock = File(root, "package-lock.json").isFile

        // 1) npm start 脚本优先（手机端默认）：简单 node 入口直跑，
        //    含 shell/生命周期保留 npm 语义。
        val startScript = scripts["start"]
        if (!startScript.isNullOrBlank()) {
            val hasLifecycle = scripts.containsKey("prestart") ||
                scripts.containsKey("poststart")
            val parsed = if (hasLifecycle) null else tokenizeSimple(startScript)
            if (parsed != null && parsed.size >= 2 && parsed[0] == "node" &&
                !parsed[1].startsWith("-")
            ) {
                val entry = resolveMain(root, parsed[1])
                if (entry != null) {
                    return ProjectInfo(
                        name, root.absolutePath,
                        "npm start → node ${parsed[1]}", warning,
                        "node", listOf(entry.absolutePath) + parsed.drop(2),
                        pkgFile.isFile, hasLock, hasDeps, missing,
                        scanPortEnvNames(root, entry),
                    )
                }
                // start 指向的入口不存在时不硬失败，落到下面识别并提示。
                warnings += "start 脚本入口不存在：${parsed[1]}"
            }
            return ProjectInfo(
                name, root.absolutePath, "npm run start", warnings.joinToString("；"),
                "npm", listOf("run", "start"), pkgFile.isFile, hasLock, hasDeps,
                missing, scanPortEnvNames(root, null),
            )
        }
        // 2) package.json main（带扩展名/目录 index 解析）。
        val mainEntry = main?.let { resolveMain(root, it) }
        if (main != null && mainEntry == null) {
            warnings += "package.json 的 main 不存在：$main"
        }
        // 3) 常见入口回退。
        val fallback = fallbackEntries.asSequence()
            .map { File(root, it) }.firstOrNull { it.isFile }
        val entry = mainEntry ?: fallback
            ?: throw IllegalArgumentException(
                "没识别到启动入口：${root.absolutePath} 里没有 start 脚本、" +
                    "main 入口，也没有 ${fallbackEntries.joinToString("/")}。" +
                    "请确认选的是项目根目录，或直接填入口文件路径。")
        val rel = entry.relativeTo(root).invariantSeparatorsPath
        return ProjectInfo(
            name, root.absolutePath, "node $rel", warnings.joinToString("；"),
            "node", listOf(entry.absolutePath), pkgFile.isFile, hasLock, hasDeps,
            missing, scanPortEnvNames(root, entry),
        )
    }

    /**
     * 导入登记（照手机端关联原目录）：只存路径/名称/端口，不复制文件；
     * 同一目录已在别的槽位时复用提示，不重复登记。
     * 返回给用户看的结果文案；识别失败抛异常由调用方提示。
     */
    @JvmStatic
    fun importProject(slot: Int, rawPath: String, port: Int): ProjectInfo {
        require(slot in 0 until SLOT_COUNT) { "Node 项目编号不对，只能开 $SLOT_COUNT 个。" }
        val info = inspect(rawPath)
        val canonical = File(info.directory).canonicalPath
        for (other in 0 until SLOT_COUNT) {
            if (other == slot) continue
            val existing = runCatching {
                Hawk.get<String>("ysc_node_project${other + 1}_path", "")
            }.getOrNull().orEmpty()
            if (existing.isNotBlank() &&
                runCatching { File(normalizePath(existing)).canonicalPath }
                    .getOrNull() == canonical
            ) {
                throw IllegalArgumentException(
                    "此目录已导入为 Node 项目 ${other + 1}，直接在那边启动即可。")
            }
        }
        Hawk.put("ysc_node_project${slot + 1}_path", info.directory)
        Hawk.put("ysc_node_project${slot + 1}_port", port.toString())
        Hawk.put("ysc_node_project${slot + 1}_name", info.name)
        if (slot == 0) {
            Hawk.put("ysc_node_project_path", info.directory)
            Hawk.put("ysc_node_project_port", port.toString())
        }
        slots[slot].projectName = info.name
        slots[slot].lastError = ""
        appendLog(slot, "已导入 ${info.name}（${info.directory}），启动方式 ${info.description}")
        return info
    }

    /** 系统目录选择器 URI → 本机目录（照手机端 SafDirectoryResolver 口径）。 */
    @JvmStatic
    fun resolveTreeUri(context: Context, uri: Uri): File {
        if (uri.scheme == "file") {
            return File(uri.path ?: throw IllegalArgumentException("目录地址无效"))
        }
        require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri)) {
            "请选择本机项目目录，不能选择单个文件"
        }
        val authority = uri.authority
            ?: throw IllegalArgumentException("目录地址缺少文件提供方")
        val documentId = DocumentsContract.getTreeDocumentId(uri)
        require(documentId.isNotBlank() && !documentId.contains('\u0000')) {
            "文件提供方返回了无效的目录 ID"
        }
        val primary = Environment.getExternalStorageDirectory()
        return when (authority) {
            "com.android.externalstorage.documents" -> {
                require(documentId.contains(':')) {
                    "无法识别本机存储目录 ID：$documentId"
                }
                val volume = documentId.substringBefore(':')
                val relative = documentId.substringAfter(':')
                val root = if (volume.equals("primary", ignoreCase = true)) primary
                else storageRoots(context).entries
                    .firstOrNull { it.key.equals(volume, ignoreCase = true) }?.value
                    ?: throw IllegalArgumentException(
                        "存储卷 $volume 未挂载或无法访问，请重新选择本机可读目录")
                if (relative.isEmpty()) root.canonicalFile
                else resolveWithin(root, relative)
                    ?: throw IllegalArgumentException("所选目录超出存储卷范围：$documentId")
            }
            "com.android.providers.downloads.documents" -> when {
                documentId == "downloads" -> File(primary, "Download").canonicalFile
                documentId.startsWith("raw:") ->
                    File(documentId.removePrefix("raw:")).canonicalFile
                documentId.startsWith("msd:") || documentId.startsWith("msf:") ||
                    documentId.toLongOrNull() != null -> {
                    val row = documentId.substringAfter(':').toLongOrNull()
                        ?: throw IllegalArgumentException("下载目录 ID 无效：$documentId")
                    val candidates = listOf(
                        DocumentsContract.buildDocumentUriUsingTree(uri, documentId),
                        ContentUris.withAppendedId(
                            MediaStore.Files.getContentUri("external"), row),
                    )
                    val path = candidates.firstNotNullOfOrNull { candidate ->
                        runCatching {
                            context.contentResolver
                                .query(candidate, arrayOf("_data"), null, null, null)
                                ?.use { cursor ->
                                    val col = cursor.getColumnIndex("_data")
                                    if (col >= 0 && cursor.moveToFirst() &&
                                        !cursor.isNull(col)
                                    ) cursor.getString(col) else null
                                }
                        }.getOrNull()
                    }?.takeIf { it.isNotBlank() }
                        ?: throw IllegalArgumentException(
                            "下载提供方未开放此目录的本机路径。" +
                                "请从内部存储或 SD 卡入口重新选择同一目录。")
                    File(path).canonicalFile
                }
                else -> throw IllegalArgumentException(
                    "无法解析此下载目录的本机路径。请从内部存储或 SD 卡入口重新选择。")
            }
            else -> throw IllegalArgumentException(
                "文件提供方 $authority 未提供受支持的本机目录路径。" +
                    "云盘和虚拟目录不能直接运行，请选择内部存储或 SD 卡中的项目。")
        }
    }

    private fun storageRoots(context: Context): Map<String, File> {
        val manager = context.getSystemService(StorageManager::class.java)
            ?: return emptyMap()
        val roots = linkedMapOf<String, File>()
        for (volume in manager.storageVolumes) {
            if (volume.isPrimary) continue
            val uuid = volume.uuid ?: continue
            val directory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                volume.directory
            } else {
                context.getExternalFilesDirs(null).filterNotNull().firstOrNull {
                    manager.getStorageVolume(it)?.uuid.equals(uuid, ignoreCase = true)
                }?.let { external ->
                    val root = external.parentFile?.parentFile?.parentFile?.parentFile
                    root?.takeIf {
                        File(it, "Android/data/${context.packageName}/files")
                            .canonicalFile == external.canonicalFile
                    }
                }
            }
            if (directory != null) roots[uuid] = directory
        }
        return roots
    }

    // ------------------------------------------------------------ 启停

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
    ) = startInternal(context, slot, path, port, 0L, onStatus)

    private fun startInternal(
        context: Context,
        slot: Int,
        path: String,
        port: Int,
        deferInstallMs: Long,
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
                // 先识别再停旧任务：路径填错时不误杀正在跑的项目。
                val info = inspect(path)
                val opts = options(slot)
                runCatching { NodeProjectRuntime.get().stop(taskId(slot)) }
                runCatching { NodeProjectRuntime.get().stop(taskId(slot) + "-install") }
                state.job?.cancel()
                state.manualStop = false
                val generation = ++state.generation
                state.lastError = ""
                state.runningPort = 0
                state.requestedPort = port
                state.projectName = info.name
                Hawk.put("ysc_node_project${slot + 1}_name", info.name)
                appendLog(slot, "启动 ${info.name}：${info.description}，端口 $port")
                if (info.warning.isNotBlank()) appendLog(slot, info.warning)
                if (info.missingDependencies.isNotEmpty() && !opts.autoInstall) {
                    // 缺包直接启动只会报 Cannot find package 并被自动
                    // 重启反复拉起；先说清缺什么、点哪里装。
                    val msg = "缺少依赖（${missingSummary(info.missingDependencies)}），" +
                        "先点「安装依赖」装完再启动，" +
                        "或打开「启动前自动安装依赖」"
                    state.lastError = msg
                    appendLog(slot, msg)
                    onStatus("$label $msg。")
                    return@launch
                }
                onStatus(
                    "$label 启动中：${info.name}（${info.description}），端口 $port…" +
                        if (info.warning.isNotBlank()) " ${info.warning}。" else "")
                state.job = scope.launch {
                    var runInfo = info
                    // 启动前自动安装依赖：node_modules 在但缺包/缺入口
                    // （如 node-fetch 没拷全）同样要装，装完复核，
                    // 还缺就不硬启动。
                    if (opts.autoInstall && info.hasDependencies &&
                        (info.missingDependencies.isNotEmpty() ||
                            !File(info.directory, "node_modules").isDirectory)
                    ) {
                        // 开软件自启缺依赖时延后装：npm 是分钟级
                        // CPU/IO/网络竞争，不与首页首批内容抢资源。
                        // 手动启动 deferInstallMs=0，立即装。
                        if (deferInstallMs > 0) {
                            appendLog(slot, "开软件自启缺依赖，延后 " +
                                "${deferInstallMs / 1000} 秒再自动安装")
                            onStatus("$label 缺少依赖，稍后自动安装，装完自动启动…")
                            delay(deferInstallMs)
                            if (state.manualStop ||
                                generation != state.generation) {
                                return@launch
                            }
                        }
                        appendLog(slot, "启动前自动安装依赖…" +
                            if (info.missingDependencies.isNotEmpty())
                                "（${missingSummary(info.missingDependencies)}）"
                            else "")
                        onStatus("$label 缺少依赖，正在自动安装，装完自动启动…")
                        val installed = runInstall(
                            app, slot, info, opts.ignoreScripts, onStatus, label)
                        if (!installed) {
                            if (!state.manualStop && generation == state.generation) {
                                onStatus("$label 自动安装依赖失败，未启动（详情看项目日志）")
                            }
                            return@launch
                        }
                        if (state.manualStop || generation != state.generation) {
                            return@launch
                        }
                        runInfo = runCatching { inspect(path) }.getOrDefault(info)
                        if (runInfo.missingDependencies.isNotEmpty()) {
                            val msg = "依赖装完仍不全" +
                                "（${missingSummary(runInfo.missingDependencies)}），" +
                                "未启动，详情看项目日志"
                            state.lastError = msg
                            appendLog(slot, msg)
                            onStatus("$label $msg。")
                            return@launch
                        }
                    }
                    if (runInfo.portEnvNames.any { it != "PORT" }) {
                        appendLog(slot, "端口 $port 通过环境变量 " +
                            runInfo.portEnvNames.joinToString("、") +
                            " 传给项目")
                    }
                    var attempts = 0
                    var installRetried = false
                    while (true) {
                        var failure: String? = null
                        var stopped = false
                        val listenedPorts = linkedSetOf<Int>()
                        // EADDRINUSE 原文可能只在 stderr/ERROR 事件里，
                        // 超时后 failure 会被超时文案覆盖，先累积下来。
                        val attemptOutput = StringBuilder()
                        try {
                            val result = NodeProjectRuntime.get().execute(
                                app,
                                RuntimeRequest(
                                    taskId = taskId(slot),
                                    projectId = taskId(slot),
                                    workingDirectory = runInfo.directory,
                                    executable = runInfo.executable,
                                    arguments = runInfo.arguments,
                                    environment = runInfo.portEnvNames
                                        .ifEmpty { listOf("PORT") }
                                        .associateWith { port.toString() },
                                    // 服务模式关：不等监听，可跑一次性命令。
                                    serviceMode = opts.serviceMode,
                                    expectedPort = if (opts.serviceMode) port else null,
                                    startupTimeoutMs = 60_000,
                                    operation = "run",
                                    projectDirectory = runInfo.directory,
                                )
                            ) { event ->
                                when (event.kind) {
                                    RuntimeEventKind.PORT -> {
                                        event.port?.let { p ->
                                            listenedPorts += p
                                            appendLog(slot, "项目已监听端口 $p" +
                                                if (opts.serviceMode && p != port)
                                                    "（填写的是 $port，继续等 $port）"
                                                else "")
                                        }
                                    }
                                    RuntimeEventKind.READY -> {
                                        state.runningPort = event.port ?: port
                                        appendLog(slot, "已监听端口 ${state.runningPort}")
                                        val shell = Hawk.get("danmaku_shell_base", "") ?: ""
                                        if (slot == 0 && shell.isBlank()) {
                                            Hawk.put("danmaku_shell_base",
                                                "http://127.0.0.1:${state.runningPort}")
                                            onStatus("$label 已启动，端口 ${state.runningPort}，壳子弹幕地址已填本机地址。")
                                        } else {
                                            onStatus("$label 已启动，端口 ${state.runningPort}，本机地址 http://127.0.0.1:${state.runningPort}。")
                                        }
                                    }
                                    RuntimeEventKind.STDOUT,
                                    RuntimeEventKind.STDERR,
                                    RuntimeEventKind.STATUS -> {
                                        if (event.kind !=
                                            RuntimeEventKind.STATUS) {
                                            attemptOutput.append(event.message)
                                                .append('\n')
                                            if (attemptOutput.length > 16000) {
                                                attemptOutput.delete(0, 8000)
                                            }
                                        }
                                        appendLog(slot, event.message)
                                    }
                                    RuntimeEventKind.ERROR -> {
                                        attemptOutput.append(event.message)
                                            .append('\n')
                                        appendLog(slot, "出错：${event.message}")
                                        val missingName =
                                            missingModuleName(event.message)
                                        onStatus(
                                            if (missingName != null) {
                                                "$label 缺少依赖 $missingName，" +
                                                    "先点「安装依赖」装完再启动。"
                                            } else if (event.message.contains(
                                                    "EADDRINUSE") ||
                                                event.message.contains(
                                                    "address already in use",
                                                    ignoreCase = true)
                                            ) {
                                                "$label 端口已被占用，" +
                                                    "详情看项目日志。"
                                            } else {
                                                "$label 出错：" +
                                                    event.message.take(160) +
                                                    "（详情看项目日志）"
                                            })
                                    }
                                    else -> {}
                                }
                            }
                            stopped = result.stopped
                            // 异常判定照手机端：超时/有错误/退出码非 0。
                            if (!result.stopped &&
                                (result.timedOut || result.error != null ||
                                    result.exitCode != 0)
                            ) {
                                failure = result.error
                                    ?: "进程已退出（退出码 ${result.exitCode}）"
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            failure = t.message ?: t.javaClass.simpleName
                        }
                        state.runningPort = 0
                        if (stopped || state.manualStop ||
                            generation != state.generation
                        ) break
                        if (failure == null) {
                            state.lastError = ""
                            appendLog(slot, "已退出（退出码 0）")
                            onStatus("$label 已退出。")
                            break
                        }
                        // 端口被占用重启多少次都一样：说清谁占着、项目
                        // 实际要听哪个口，不进自动重启循环干等。
                        val failureText = failure + "\n" + attemptOutput
                        if (failureText.contains("EADDRINUSE") ||
                            failureText.contains("address already in use",
                                ignoreCase = true)
                        ) {
                            val occupied = Regex(
                                "(?:address already in use|EADDRINUSE)" +
                                    "[^\\n]{0,80}?(?::(\\d{2,5})\\b" +
                                    "|port\\s+(\\d{2,5})\\b)",
                                RegexOption.IGNORE_CASE)
                                .find(failureText)?.let {
                                    it.groupValues[1]
                                        .ifBlank { it.groupValues[2] }
                                        .toInt()
                                }?.takeIf { it in 1..65535 }
                            val occupant = occupied?.let { op ->
                                slots.withIndex().firstOrNull { (i, s) ->
                                    i != slot && s.job?.isActive == true &&
                                        (s.runningPort == op ||
                                            s.requestedPort == op)
                                }
                            }
                            val msg = buildString {
                                append("端口 ${occupied ?: port} 已被占用")
                                if (occupant != null) {
                                    append("（Node 项目 " +
                                        "${occupant.index + 1} 正在用）")
                                }
                                if (occupied != null && occupied != port) {
                                    append("，项目实际要监听 $occupied、" +
                                        "不是填写的 $port，可能写死了端口" +
                                        "或不认端口设置")
                                }
                                append("，先停占用它的项目或换个端口再启动")
                            }
                            state.lastError = msg
                            appendLog(slot, "已退出：$failure")
                            appendLog(slot, msg)
                            onStatus("$label $msg。")
                            break
                        }
                        // 听了别的口却一直不听填写的口：写死端口的项目
                        // 重启也一样，直接说清实际端口，不干等超时循环。
                        if (opts.serviceMode && listenedPorts.isNotEmpty() &&
                            port !in listenedPorts
                        ) {
                            val msg = "项目实际监听端口 " +
                                listenedPorts.joinToString("、") +
                                "，没有监听填写的 $port，可能写死了端口" +
                                "或不认端口设置；把填写端口改成实际端口，" +
                                "或改项目配置后再启动"
                            state.lastError = msg
                            appendLog(slot, "已退出：$failure")
                            appendLog(slot, msg)
                            onStatus("$label $msg。")
                            break
                        }
                        // 缺包失败重启多少次都一样：自动安装开着就装一次
                        // 再试（传递/未声明依赖），关着就说清点哪里装，
                        // 不进自动重启循环。
                        val missingName = missingModuleName(failure)
                        if (missingName != null) {
                            if (opts.autoInstall && !installRetried &&
                                runInfo.hasPackageJson
                            ) {
                                installRetried = true
                                appendLog(slot,
                                    "缺依赖 $missingName，自动安装后重试…")
                                onStatus("$label 缺少依赖 $missingName，" +
                                    "正在自动安装，装完自动启动…")
                                val installed = runInstall(
                                    app, slot, runInfo, opts.ignoreScripts,
                                    onStatus, label)
                                if (state.manualStop ||
                                    generation != state.generation
                                ) break
                                if (installed) {
                                    runInfo = runCatching { inspect(path) }
                                        .getOrDefault(runInfo)
                                    continue
                                }
                            }
                            val msg = "缺少依赖 $missingName，" +
                                "先点「安装依赖」装完再启动"
                            state.lastError = msg
                            appendLog(slot, "已退出：$failure")
                            appendLog(slot, msg)
                            onStatus("$label $msg。")
                            break
                        }
                        state.lastError = failure
                        // 异常后自动重启（照手机端）：最多 3 次，1/2/4 秒退避；
                        // 手动停止不重启（manualStop/generation 判定）。
                        if (!opts.autoRestart || attempts >= 3) {
                            appendLog(slot, "已退出：$failure")
                            onStatus("$label 已退出：" + failure.take(160) +
                                "（详情看项目日志）")
                            break
                        }
                        attempts++
                        val delayMs = 1_000L shl (attempts - 1)
                        appendLog(slot, "异常退出：$failure")
                        appendLog(slot,
                            "${delayMs / 1000} 秒后自动重启（$attempts/3）")
                        onStatus("$label 异常退出，${delayMs / 1000} 秒后自动重启" +
                            "（$attempts/3）…")
                        delay(delayMs)
                        if (state.manualStop || generation != state.generation) break
                        appendLog(slot, "自动重启第 $attempts 次：${runInfo.description}")
                    }
                }
            } catch (t: Throwable) {
                slots[slot].lastError = t.message ?: t.javaClass.simpleName
                appendLog(slot, "启动失败：${slots[slot].lastError}")
                onStatus("$label 启动失败：" + slots[slot].lastError.take(200))
            }
        }
    }

    private val autoStartOnce = AtomicBoolean(false)

    /**
     * 开软件自启（照手机端）：打开应用后自动拉起勾了自启且已导入的
     * 项目；每进程只扫一次，延后几秒不跟首帧/首次部署抢资源。
     * 目录不存在的槽位跳过并记日志，不报失败状态。
     */
    @JvmStatic
    fun autoStartProjects(context: Context) {
        if (!autoStartOnce.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            // 首页稳定后再逐槽错开自启，不与启动视频/快照/接口/
            // 首批海报抢 CPU 与 IO；32 位轻量档再晚一点。
            delay(if (Ui.lite32()) 18_000 else 12_000)
            var started = 0
            for (slot in 0 until SLOT_COUNT) {
                if (!options(slot).autoStart || isRunning(slot)) continue
                val path = runCatching {
                    Hawk.get<String>("ysc_node_project${slot + 1}_path", "")
                }.getOrNull().orEmpty().ifBlank {
                    if (slot == 0) runCatching {
                        Hawk.get<String>("ysc_node_project_path", "")
                    }.getOrNull().orEmpty() else ""
                }
                if (path.isBlank()) continue
                if (!File(normalizePath(path)).exists()) {
                    appendLog(slot, "开软件自启跳过：目录不存在 $path")
                    continue
                }
                val portText = runCatching {
                    Hawk.get<String>("ysc_node_project${slot + 1}_port", "")
                }.getOrNull().orEmpty()
                val port = portText.toIntOrNull()
                    ?.takeIf { it in 1..65535 } ?: defaultPort(slot)
                if (started > 0) delay(2_000)
                started++
                appendLog(slot, "开软件自启：自动启动，端口 $port")
                startInternal(app, slot, path, port, 20_000) { msg ->
                    appendLog(slot, msg)
                }
            }
        }
    }

    /** 真正跑 npm 安装；手动安装与启动前自动安装共用。返回是否成功。 */
    private suspend fun runInstall(
        app: Context,
        slot: Int,
        info: ProjectInfo,
        ignoreScripts: Boolean,
        onStatus: (String) -> Unit,
        label: String,
    ): Boolean {
        val command = if (info.hasLockfile) "ci" else "install"
        val state = slots[slot]
        appendLog(slot, "npm $command（${info.name}）" +
            if (ignoreScripts) " --ignore-scripts" else "")
        if (ignoreScripts) {
            appendLog(slot, "npm 兼容模式跳过全部生命周期脚本" +
                "（包括 postinstall）；部分原生依赖可能不可用")
        }
        onStatus("$label 正在安装依赖（npm $command），输出看项目日志…")
        return try {
            val result = NodeProjectRuntime.get().execute(
                app,
                RuntimeRequest(
                    taskId = taskId(slot) + "-install",
                    projectId = taskId(slot),
                    workingDirectory = info.directory,
                    executable = "npm",
                    arguments = listOf(
                        command, "--no-audit", "--no-fund",
                        "--foreground-scripts") +
                        if (ignoreScripts) listOf("--ignore-scripts")
                        else emptyList(),
                    serviceMode = false,
                    operation = "install",
                    executionTimeoutMs = 20 * 60_000L,
                    projectDirectory = info.directory,
                )
            ) { event ->
                when (event.kind) {
                    RuntimeEventKind.STDOUT,
                    RuntimeEventKind.STDERR,
                    RuntimeEventKind.STATUS ->
                        appendLog(slot, event.message)
                    RuntimeEventKind.ERROR ->
                        appendLog(slot, "出错：${event.message}")
                    else -> {}
                }
            }
            when {
                result.stopped -> {
                    onStatus("$label 安装依赖已停止。")
                    false
                }
                result.exitCode == 0 && result.error == null -> {
                    appendLog(slot, "依赖安装完成")
                    onStatus("$label 依赖安装完成，可以启动项目了。")
                    true
                }
                else -> {
                    state.lastError = result.error
                        ?: "npm $command 退出码 ${result.exitCode}"
                    appendLog(slot, "安装失败：${state.lastError}")
                    onStatus("$label 安装依赖失败：" +
                        state.lastError.take(160) + "（详情看项目日志）")
                    false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            state.lastError = t.message ?: t.javaClass.simpleName
            appendLog(slot, "安装失败：${state.lastError}")
            onStatus("$label 安装依赖失败：" +
                state.lastError.take(160) + "（详情看项目日志）")
            false
        }
    }

    /** 安装依赖（照手机端：有锁文件 npm ci，否则 npm install）。 */
    @JvmStatic
    fun installDependencies(
        context: Context,
        slot: Int,
        path: String,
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
                if (isRunning(slot)) {
                    onStatus("$label 正在运行，先停止项目再安装依赖。")
                    return@launch
                }
                val info = inspect(path)
                require(info.hasPackageJson) {
                    "项目中没有 package.json，无法执行 npm 安装。"
                }
                val state = slots[slot]
                state.lastError = ""
                state.manualStop = false
                state.job = scope.launch {
                    val ok = runInstall(app, slot, info,
                        options(slot).ignoreScripts, onStatus, label)
                    if (ok) {
                        val after = runCatching { inspect(path) }.getOrNull()
                        if (after != null &&
                            after.missingDependencies.isNotEmpty()
                        ) {
                            val msg = "依赖装完仍不全" +
                                "（${missingSummary(after.missingDependencies)}），" +
                                "详情看项目日志"
                            state.lastError = msg
                            appendLog(slot, msg)
                            onStatus("$label $msg。")
                        }
                    }
                }
            } catch (t: Throwable) {
                slots[slot].lastError = t.message ?: t.javaClass.simpleName
                onStatus("$label 安装依赖失败：" + slots[slot].lastError.take(200))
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
        // 先置手动停止并推进代次：异常自动重启的退避等待立刻失效，
        // 手动停止不会被自动重启拉起（照手机端）。
        val state = slots[slot]
        state.manualStop = true
        state.generation++
        scope.launch {
            val stopped = runCatching { NodeProjectRuntime.get().stop(taskId(slot)) }
                .getOrDefault(false)
            val stoppedInstall = runCatching {
                NodeProjectRuntime.get().stop(taskId(slot) + "-install")
            }.getOrDefault(false)
            val wasActive = state.job?.isActive == true
            state.job?.cancel()
            state.job = null
            state.runningPort = 0
            state.requestedPort = 0
            appendLog(slot, "已停止")
            onStatus(
                if (stopped || stoppedInstall || wasActive) "$label 已停止。"
                else "$label 未在运行。")
        }
    }
}
