package com.kaze.newage.data

import android.content.Context
import com.kaze.newage.data.model.CoreType
import com.kaze.newage.data.model.ServerInstance
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** 实例持久化模型（序列化友好） */
@Serializable
data class StoredInstance(
    val id: String,
    val name: String,
    val coreType: String,
    val mcVersion: String,
    val javaMajor: Int,
    val memoryMb: Int,
    val nogui: Boolean,
    val autoRestart: Boolean,
    val maxRestarts: Int,
    val dirPath: String,
    val extraJvmArgs: String = "",
    val pinned: Boolean = false,
    val autoBackup: Boolean = false,
    // 核心更新用：旧存档没有这两个键，默认值 + ignoreUnknownKeys 保证读得出来（视为未知）
    val coreBuild: String = "",
    val coreDownloadUrl: String = "",
    /** 基岩版服务端标记（旧存档没有该键，默认 false → 视为 Java 版） */
    val bedrock: Boolean = false,
) {
    fun toInstance(): ServerInstance = ServerInstance(
        id = id,
        name = name,
        coreType = CoreType.entries.firstOrNull { it.name == coreType } ?: CoreType.CUSTOM,
        mcVersion = mcVersion,
        javaMajor = javaMajor,
        memoryMb = memoryMb,
        nogui = nogui,
        autoRestart = autoRestart,
        maxRestarts = maxRestarts,
        dir = File(dirPath),
        extraJvmArgs = extraJvmArgs,
        pinned = pinned,
        autoBackup = autoBackup,
        coreBuild = coreBuild,
        coreDownloadUrl = coreDownloadUrl,
        bedrock = bedrock,
    )

    companion object {
        fun from(instance: ServerInstance): StoredInstance = StoredInstance(
            id = instance.id,
            name = instance.name,
            coreType = instance.coreType.name,
            mcVersion = instance.mcVersion,
            javaMajor = instance.javaMajor,
            memoryMb = instance.memoryMb,
            nogui = instance.nogui,
            autoRestart = instance.autoRestart,
            maxRestarts = instance.maxRestarts,
            dirPath = instance.dir.absolutePath,
            extraJvmArgs = instance.extraJvmArgs,
            pinned = instance.pinned,
            autoBackup = instance.autoBackup,
            coreBuild = instance.coreBuild,
            coreDownloadUrl = instance.coreDownloadUrl,
            bedrock = instance.bedrock,
        )
    }
}

/** 实例存储：内存 StateFlow + JSON 文件持久化；实例目录支持自定义（SAF 选择） */
class InstanceStore(
    context: Context,
    private val prefs: com.kaze.newage.data.prefs.SettingsPrefs,
) {

    private val context: Context = context.applicationContext
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    /** 首次加载用的 IO 作用域：不能让 Application.onCreate 等它 */
    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    /**
     * 实例库落在**内部** `filesDir`。
     *
     * 原来用 `getExternalFilesDir(null)`：
     *  1. 它可能返回 **null**（外部存储未挂载），`File(null, "instances.json")` 会退化成
     *     相对进程 CWD 的路径 —— 写不进去，而 [save] 又把异常吞了，用户看到实例"建好了"、
     *     重启后全没了；
     *  2. Android 7–10 上外部目录任何持有 WRITE_EXTERNAL_STORAGE 的应用都能改写，
     *     实例库被改等于数据丢失/被指向别的 jar。
     * 旧位置的文件会在 [migrateLegacyStore] 里一次性迁过来。
     */
    private val storeFile: File = File(context.filesDir, "instances.json")
    private val backupFile: File = File(context.filesDir, "instances.json.bak")

    /** 旧版把实例库放在这里（外部私有目录），仅用于一次性迁移 */
    private val legacyStoreFile: File? =
        runCatching { context.getExternalFilesDir(null)?.let { File(it, "instances.json") } }.getOrNull()

    /**
     * 实例库最近一次读写出的问题。这类失败必须让用户看见：否则实例"建好了"却会在重启后消失。
     *
     * 读取告警与保存错误**分开**两个流：合成一条的话，损坏提示会在紧随其后的那次
     * `save()` 成功时被抹掉，而那次 save 写的恰恰是"恢复出来的子集"，用户就看不到
     * 自己丢了东西。
     */
    private val _loadWarning = MutableStateFlow<String?>(null)
    val loadWarning: StateFlow<String?> = _loadWarning.asStateFlow()

    private val _saveError = MutableStateFlow<String?>(null)
    val saveError: StateFlow<String?> = _saveError.asStateFlow()

    private val _instances = MutableStateFlow<List<ServerInstance>>(emptyList())
    val instances: StateFlow<List<ServerInstance>> = _instances.asStateFlow()

    init {
        // 构造发生在 **Application.onCreate 的主线程**上，所以这里只做**必须立刻生效**的事：
        // 两次迁移都会改写实例记录里的目录路径，调用方（界面、启动服务端）随读随用，
        // 必须同步完成 —— 但两次迁移都很便宜：前者是最多一次文件拷贝（且只在旧库里存在文件
        // 时才发生），后者是同一分区内的 rename，几 GB 的世界也是瞬间完成。
        //
        // 真正贵的部分（读 instances.json、对共享存储做可写探针、扫描实例根下的每个目录、
        // 最后把 JSON 写回去）不在这里做主线程 I/O —— 实例目录可能在共享存储或 SD 卡上
        //（FUSE / sdcardfs 单次读几十到几百毫秒），全部压在冷启动的关键路径上会直接拖长首帧、
        // 慢卡上是肉眼可见的白屏。改为丢到 IO 上跑：结果通过 [instances] 这个 StateFlow
        // 推给界面，扫完自然刷新，期间界面看到的是空列表（和"还没扫完"语义一致）。
        migrateLegacyStore()
        migrateInstancesToSharedRoot()
        scope.launch { runCatching { rescan() } }
    }

    /** 把旧版放在外部私有目录的实例库迁到内部（只做一次，且不覆盖已有的内部文件） */
    private fun migrateLegacyStore() {
        runCatching {
            val legacy = legacyStoreFile ?: return
            if (storeFile.isFile || !legacy.isFile) return
            legacy.copyTo(storeFile, overwrite = false)
        }
    }

    /** 重新加载：读 JSON + 扫描实例根目录（切换自定义目录后调用，可直接识别新目录里的既有服务端）。
     *  与 add/remove/rename 同锁：多个协程（下载完成/删实例/切目录）并发时防丢更新 */
    @Synchronized
    fun rescan() {
        val before = _instances.value
        val fileBefore = storeFileSnapshot()
        _instances.value = load()
        // 迁移必须放在 load() 之后：要按已加载的实例列表同步它们记录的目录
        migrateInstancesToSharedRoot()
        val after = _instances.value
        // 两道**防覆盖闸**（CI 实锤过：init 的后台扫描把外部直改的 instances.json 盖回旧快照，
        // 用户刚写进库的记录就没了）：
        //  1. 扫描结果与内存一致 → 文件本来就是这份内容的来源，重写一遍零收益，
        //     只平白制造"后台扫描的旧快照盖掉新文件"的窗口；
        //  2. 扫描期间文件被外部改过（用户并发增删改落盘 / 测试直写库）→ 本次扫描
        //     基于旧文件，回写会丢外部的新数据 → 跳过并记日志。
        // 少一次回写的最坏代价是"目录扫描的恢复项晚一轮落盘"，远小于丢数据。
        if (after != before) {
            if (fileBefore == storeFileSnapshot()) {
                save()
            } else {
                android.util.Log.w("KazeSLauncher", "instances.json 在扫描期间被外部修改，跳过本次回写")
            }
        }
    }

    /** instances.json 当前内容的快照（不存在 = null）；读写失败按 null 处理，只影响回写判断 */
    private fun storeFileSnapshot(): String? =
        runCatching { storeFile.takeIf { it.isFile }?.readText() }.getOrNull()

    /**
     * 共享存储里的默认实例根：`<手机根目录>/KazeS`，例如 `/sdcard/KazeS`。
     *
     * 放这里是让**存档、服务端 jar、运行日志、备份**都在用户能直接看到的地方 ——
     * 传存档、手动备份、用文件管理器翻世界文件夹，都不需要 root，也不用记
     * `Android/data/...` 这种路径。
     */
    fun sharedRoot(): File? = runCatching {
        @Suppress("DEPRECATION")
        val base = android.os.Environment.getExternalStorageDirectory() ?: return null
        File(base, "KazeS")
    }.getOrNull()

    /**
     * 目录是否**真的可写**。
     *
     * 只看 `isDirectory` 不够：没有共享存储权限（Android 11+ 的「所有文件访问」或
     * 11 以下的 WRITE_EXTERNAL_STORAGE）时目录可能建得出来却写不进去，那样实例会
     * 建到一半才失败。这里实地写一个探针文件。
     */
    private fun ensureWritable(dir: File): Boolean = runCatching {
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val probe = File(dir, ".kaze-write-probe")
        probe.writeText("ok")
        probe.delete()
        true
    }.getOrDefault(false)

    /**
     * 把旧默认根（app 外部私有目录 `Android/data/<pkg>/files/instances`）里已有的实例
     * 搬到共享根。同一分区内是 rename，几 GB 也是瞬间完成；搬不动就跳过（实例记录里的
     * 路径是绝对的，留在原处照常能用，只是不在 KazeS 里）。
     *
     * 搬完必须同步实例记录里的 dirPath，否则重启后指向已经不存在的旧目录。
     *
     * 这里**不是** `@Synchronized`：它由 [rescan]（持锁）或构造器（还没有并发读者）调用，
     * 自己再加锁就会变成同一线程重入 —— Kotlin 的 `@Synchronized` 用可重入监视器实现，
     * 重入其实没问题，但"这个函数假定调用方已经持锁"这件事要写明，免得日后被当独立入口调。
     */
    private fun migrateInstancesToSharedRoot() {
        if (prefs.instanceDirPath.value.isNotBlank()) return // 用户自己指定了目录，不动
        val target = sharedRoot() ?: return
        if (!ensureWritable(target)) return
        runCatching {
            val old = File(context.getExternalFilesDir(null), "instances")
            // 注意：这里原来写的是 `if (!old.isDirectory) return` —— 那是**非局部返回**，
            // 会直接跳出 migrateInstancesToSharedRoot（虽然结果等价，但语义容易误读，
            // 且后续若有人在 return 之后追加代码就会被静默跳过）。改成正常的分支。
            if (old.isDirectory) {
                val oldCanon = runCatching { old.canonicalPath }.getOrElse { old.absolutePath }
                val newCanon = runCatching { target.canonicalPath }.getOrElse { target.absolutePath }
                if (oldCanon != newCanon && !newCanon.startsWith(oldCanon)) {
                    val dirs = old.listFiles()?.filter { it.isDirectory } ?: emptyList()
                    val moved = mutableMapOf<String, String>()
                    dirs.forEach { src ->
                        val dst = File(target, src.name)
                        if (dst.exists()) return@forEach
                        if (src.renameTo(dst)) moved[src.absolutePath] = dst.absolutePath
                    }
                    if (moved.isNotEmpty()) {
                        _instances.value = _instances.value.map { inst ->
                            moved[inst.dir.absolutePath]?.let { inst.copy(dir = File(it)) } ?: inst
                        }
                    }
                }
            }
        }
    }

    /**
     * 实例根目录，按优先级：
     *  1. 用户在「设置 → 存储」里指定的目录；
     *  2. **共享存储的 `KazeS/`**（`/sdcard/KazeS`）—— 默认值，用户能直接用文件管理器看到；
     *  3. app 外部私有目录 `Android/data/<pkg>/files/instances` —— 没拿到共享存储权限时的兜底。
     *
     * 第 2 步必须**实地探测可写**才能采用：Android 11+ 需要「所有文件访问」、
     * 11 以下需要 WRITE_EXTERNAL_STORAGE，没授权时目录可能建得出来却写不进去。
     */
    fun instancesRoot(): File {
        val custom = prefs.instanceDirPath.value.takeIf { it.isNotBlank() }
            ?.let { File(it) }
            ?.takeIf { it.isDirectory }
        if (custom != null) return custom.apply { mkdirs() }

        sharedRoot()?.let { if (ensureWritable(it)) return it }
        return File(context.getExternalFilesDir(null), "instances").apply { mkdirs() }
    }

    /**
     * 取一个可用的实例目录（不与已有非空目录冲突）。
     *
     * 两道防线：
     *  1. [sanitize] 去掉首尾点号，使 "." / ".." 不可能成为目录名；
     *  2. 这里再用 canonicalPath 断言结果确实落在实例根之内。
     *
     * 为什么必须防：`File(instancesRoot(), "..")` 会被系统解析到实例根的**父目录**
     * （默认 = 应用外部私有目录 `files/`，里面装着全部实例、世界存档与 instances.json），
     * 而删除实例时会 `deleteRecursively()`——一个名为 ".." 的实例被删除就等于清空全部数据；
     * 名为 "." 则直接指向实例根本身，同样一次删光。
     *
     * 同名不再复用：向导的默认名是「核心-版本」，用户不改名连续建两次会落到同一目录，
     * 第二条实例的 core jar 覆盖第一条的、新建时的 propsOverride 还会改写第一条的
     * server.properties（端口/正版验证/游戏模式被换掉），而两条记录指向同一目录互相踩。
     *
     * `@Synchronized` 与 [rescan] / [add] 同锁：连点两次（或下载与导入并发）时，
     * 两个调用会各自"看到没有冲突"然后落到同一个目录 —— 于是两条实例记录共用一份目录，
     * 与上面那条"同名复用"是同一个后果。"已存在且非空"的判断必须与建目录在同一个临界区里。
     */
    @Synchronized
    fun createInstanceDir(name: String): File {
        val root = instancesRoot()
        val canonicalRoot = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }
        val base = sanitize(name)
        var dir = File(canonicalRoot, base)
        var n = 2
        // 已存在且非空才让位；空目录可以复用（下载失败后重试的场景）
        while (dir.exists() && !dir.listFiles().isNullOrEmpty()) {
            dir = File(canonicalRoot, "$base ($n)")
            n++
        }
        val canonicalDir = runCatching { dir.canonicalFile }.getOrElse { dir.absoluteFile }
        check(
            canonicalDir.path == canonicalRoot.path ||
                canonicalDir.path.startsWith(canonicalRoot.path + File.separator)
        ) { "实例名不合法：$name" }
        canonicalDir.mkdirs()
        return canonicalDir
    }

    @Synchronized
    fun add(instance: ServerInstance) {
        // update{} 而不是 value = value + x：并发 add（下载与导入同时完成）时
        // 读-改-写会互相覆盖，丢掉其中一个实例
        _instances.update { it + instance }
        save()
    }

    @Synchronized
    fun remove(id: String) {
        // update{} 与 add 保持同一套写法：即便将来去掉 @Synchronized，
        // 读-改-写也不会互相覆盖
        _instances.update { list -> list.filterNot { it.id == id } }
        save()
    }

    /** 重命名实例（只改软件里的显示名，不影响目录/server.properties/MOTD） */
    @Synchronized
    fun rename(id: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        _instances.update { list ->
            list.map { if (it.id == id) it.copy(name = trimmed) else it }
        }
        save()
    }

    fun get(id: String): ServerInstance? = _instances.value.firstOrNull { it.id == id }

    private fun load(): List<ServerInstance> {
        // 1) 正常读 JSON。**读失败**与**解析失败**必须走同一条留档 + 回退备份的路径：
        //    "文件不存在"和"readText 抛 IO"（权限、空间、FUSE 短读、外部目录被拔）是两件
        //    完全不同的事，旧实现把它们收敛进 `.getOrNull()` 的同一个 null → 都当成空列表，
        //    紧接着 rescan() 把空列表 save() 回去 —— 一次读失败就把用户的全部实例记录
        //    永久抹掉，而且因为没走留档分支，连"读过一次失败"都看不到。
        _loadWarning.value = null
        val read = runCatching { storeFile.takeIf { it.isFile }?.readText() }
        val text = read.getOrNull()
        val fromJson: List<ServerInstance> = when {
            read.isFailure -> recoverAfterStoreFailure(read.exceptionOrNull())
            text == null -> emptyList() // 真的没有文件：首次启动
            else -> runCatching {
                json.decodeFromString<List<StoredInstance>>(text).map { it.toInstance() }
            }.getOrElse { e -> recoverAfterStoreFailure(e) }
        }

        // 2) 目录扫描恢复：JSON 丢失（内部存储不可靠）但实例目录还在时重建记录。
        //    必须把「JSON 里已有的 id」传进去：恢复出来的 id 原来是目录名，而正常创建的实例
        //    id 是随机 UUID —— 两者本来不会相等，但只要有一条记录（手改过的 JSON、旧版本写的
        //    库、用户把目录名改成跟某条记录 id 一样）撞上，下面按 id 去重就会把**真实记录**丢掉，
        //    留下一条元数据（核心类型/内存/MC 版本）全是猜出来的恢复项。
        val recovered = recoverFromDirs(fromJson.map { it.id }.toSet())

        // 合并：JSON 优先，目录里多出的实例补回来
        val merged = fromJson + recovered.filter { r -> fromJson.none { it.id == r.id || it.dir == r.dir } }

        // 3) 迁移：新版 MC（26.x 起，如 26.1.1）需要 Java 25；旧档 javaMajor 21 直接启动会报
        // UnsupportedClassVersionError（实测 bundler class file 69.0）
        return merged.map { inst ->
            val m = Regex("""(\d+)\.(\d+)""").find(inst.mcVersion)
            // toIntOrNull：instances.json 是用户可手改的（同文件注释已承认），
            // 一个 "mcVersion": "99999999999.1" 会让 toInt() 抛 NumberFormatException，
            // 而调用链上游是 UI 的「重新扫描」入口且无 try/catch —— 直接闪退。
            if (m != null && (m.groupValues[1].toIntOrNull() ?: 0) >= 26 && inst.javaMajor < 25) {
                inst.copy(javaMajor = 25)
            } else inst
        }
    }

    /**
     * 实例库读/解析失败的统一善后：坏文件留档 → 退回上一次的备份 → 写进 [loadWarning]。
     *
     * 解析失败时把半截文件 rename 走，是为了不让它挡住下一次启动 —— 但**绝不能**顺手
     * 把它删掉：那半截里往往还留着用户手改过的实例名/目录路径，是最后的手工抢救线索。
     * 返回空列表是最后手段，此时 [loadWarning] 一定有值，界面必须让用户看见。
     */
    private fun recoverAfterStoreFailure(e: Throwable?): List<ServerInstance> {
        val archived = runCatching {
            val dst = File(storeFile.parentFile, storeFile.name + ".corrupt-" + System.currentTimeMillis())
            storeFile.renameTo(dst)
        }.getOrDefault(false)
        _loadWarning.value = buildString {
            append("实例列表读取失败：").append(e?.message ?: e?.javaClass?.simpleName ?: "未知原因")
            if (archived) append("（原文件已留档为 instances.json.corrupt-…）")
        }
        return runCatching {
            backupFile.takeIf { it.isFile }?.readText()?.let { b ->
                json.decodeFromString<List<StoredInstance>>(b).map { it.toInstance() }
            }
        }.getOrNull() ?: emptyList()
    }

    /**
     * 从实例目录重建：vanilla-X.Y.Z.jar / paper-X.jar 等文件名推断元数据。
     *
     * @param takenIds JSON 里已经存在的实例 id。恢复项的 id 取目录名，所以必须先避开这些 id ——
     *   撞上就等于用一条猜出来的记录顶掉用户的真实记录（见 [load]）。撞了就加序号后缀，
     *   目录名本身不变（`dir` 才是这条记录的全部依据）。
     */
    private fun recoverFromDirs(takenIds: Set<String> = emptySet()): List<ServerInstance> {
        val root = instancesRoot()
        return try {
            // 跳过隐藏目录与备份/恢复临时目录：BackupManager 的 restore_tmp_*/restore_old_*
            // 里也有 .jar，被扫到就会在实例列表里冒出指向临时目录的"幻影实例"，
            // 而且 rescan() 会把它写进 JSON 长期留存。
            val dirs = root.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") && !it.name.startsWith("restore_") }
                ?: emptyList()
            val usedIds = takenIds.toMutableSet()
            dirs.mapNotNull { dir ->
                val jar = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".jar") && !it.name.contains("installer", true) }
                    ?: return@mapNotNull null
                val name = jar.name.removeSuffix(".jar")
                val parts = name.split("-")
                val core = when {
                    parts.firstOrNull()?.equals("vanilla", true) == true -> CoreType.VANILLA
                    parts.firstOrNull()?.equals("paper", true) == true -> CoreType.PAPER
                    else -> CoreType.CUSTOM
                }
                val mcVersion = parts.getOrNull(1)?.takeIf { it.firstOrNull()?.isDigit() == true } ?: ""
                var id = dir.name
                var n = 2
                while (!usedIds.add(id)) {
                    id = "${dir.name}#$n"
                    n++
                }
                ServerInstance(
                    id = id,
                    name = dir.name,
                    coreType = core,
                    mcVersion = mcVersion,
                    javaMajor = com.kaze.newage.data.model.JavaVersionInference.infer(mcVersion),
                    memoryMb = 2048,
                    nogui = true,
                    autoRestart = false,
                    maxRestarts = 3,
                    dir = dir,
                )
            }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * 原子写实例库：先写 `instances.json.tmp` 并 `fd.sync()`，再 rename 覆盖正式文件，
     * 写成功前把上一份留成 `instances.json.bak`。
     *
     * 原来的 `writeText` 是"先截断再写"：进程被杀 / 掉电 / FUSE 短写都会留下半截 JSON，
     * 而 [load] 解析失败会静默返回空列表、紧接着 [rescan] 又写回去 —— 实例全没了。
     * rename 在同一文件系统上是原子的，所以正式文件要么是旧的完整内容、要么是新的完整内容。
     *
     * 失败不再静默：[saveError] 会带上原因，界面据此提示。
     */
    private fun save(): Boolean = try {
        storeFile.parentFile?.mkdirs()
        val text = Json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(StoredInstance.serializer()),
            _instances.value.map { StoredInstance.from(it) },
        )
        val tmp = File(storeFile.parentFile, storeFile.name + ".tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (storeFile.isFile) runCatching { storeFile.copyTo(backupFile, overwrite = true) }
        if (!tmp.renameTo(storeFile)) {
            // 少数文件系统上 rename 可能失败，退回覆盖写（至少 tmp 已落盘）
            runCatching { tmp.copyTo(storeFile, overwrite = true) }
            tmp.delete()
        }
        _saveError.value = null
        true
    } catch (e: Exception) {
        _saveError.value = "实例列表保存失败：${e.message ?: e.javaClass.simpleName}"
        false
    }

    /**
     * 改实例的内存分配（`-Xmx`/`-Xms`）。
     *
     * 真机需求："创建完实例，还是可以像创建时那样编辑内存分配"。以前范围与对齐规则只写在
     * 创建向导里，实例建好之后就再也改不了内存了。规则现在收到 [MemoryLimits]，
     * 向导与详情页共用同一套，值一律过一遍 [MemoryLimits.clamp]。
     *
     * 注意：内存是**启动参数**，这里只落盘，不影响正在跑的进程（生效时机由调用方说明）。
     */
    /**
     * 下面六个 setter 此前**既无 @Synchronized、又用 `_instances.value = …` 读-改-写**，
     * 而 add/remove/rename 三者都有 @Synchronized。后果是真实会踩到的两类错误：
     *
     *  1. **删除被回滚**：详情页/世界页用 `remember(instance.id)` 持有自己的组合，
     *     用户在列表页删掉实例（remove 已落盘）后，详情页那次 setNogui 仍拿着
     *     "含已删实例"的旧快照写回并 save() —— 已删实例被重新写进 instances.json，
     *     表现为"删了又回来"。
     *  2. **字段丢失**：两个 setter 并发时后写覆盖前写，另一处修改静默丢失。
     *
     * 现在统一 `@Synchronized` + `update{}`（与 add 的做法一致；@Synchronized 可重入，
     * 内部再调 save() 是安全的）。
     */

    @Synchronized
    fun setMemory(id: String, memoryMb: Int) {
        val mb = com.kaze.newage.core.server.MemoryLimits.clamp(memoryMb)
        _instances.update { list ->
            list.map { if (it.id == id) it.copy(memoryMb = mb) else it }
        }
        save()
    }

    /** nogui 开关（启动参数） */
    @Synchronized
    fun setNogui(id: String, nogui: Boolean) {
        _instances.update { list ->
            list.map { if (it.id == id) it.copy(nogui = nogui) else it }
        }
        save()
    }

    /**
     * 自定义 JVM 附加参数（空格分隔；启动时拼进 java 命令行）。
     * 只落盘不改在跑进程 —— 生效时机由调用方说明（"重启后生效"）。
     */
    @Synchronized
    fun setExtraJvmArgs(id: String, args: String) {
        val normalized = args.trim().replace(Regex("\\s+"), " ")
        _instances.update { list ->
            list.map { if (it.id == id) it.copy(extraJvmArgs = normalized) else it }
        }
        save()
    }

    /** 置顶：服务端列表排序时置顶的排最前（组内保持原顺序） */
    @Synchronized
    fun setPinned(id: String, pinned: Boolean) {
        _instances.update { list ->
            list.map { if (it.id == id) it.copy(pinned = pinned) else it }
        }
        save()
    }

    /**
     * 改实例使用的 Java 大版本（8 / 17 / 21 / 25）。
     *
     * 只落盘，不改正在跑的进程 —— 生效时机由调用方在控制台说明（"重启后生效"）。
     * 允许用户覆盖自动推断值，是因为同一台设备可能装了多个 Java，也有整合包明确要求特定版本。
     */
    @Synchronized
    fun setJavaMajor(id: String, javaMajor: Int) {
        if (javaMajor <= 0) return
        _instances.update { list ->
            list.map { if (it.id == id) it.copy(javaMajor = javaMajor) else it }
        }
        save()
    }

    /** 停服自动备份开关（见 BackupManager.autoBackup：进程退出收尾处调用） */
    @Synchronized
    fun setAutoBackup(id: String, enabled: Boolean) {
        _instances.update { list ->
            list.map { if (it.id == id) it.copy(autoBackup = enabled) else it }
        }
        save()
    }

    /**
     * 崩溃自动重启开关（实现见 DefaultServerManager.handleExit：按 restartCount/maxRestarts
     * 决定是否拉起，成功启动后计数清零）。
     *
     * 以前这个字段只有持久化与启动逻辑，**界面上没有任何入口** —— 等于功能存在但没人能开。
     */
    @Synchronized
    fun setAutoRestart(id: String, enabled: Boolean) {
        _instances.update { list ->
            list.map { if (it.id == id) it.copy(autoRestart = enabled) else it }
        }
        save()
    }

    /** 连续自动重启上限（1..20） */
    @Synchronized
    fun setMaxRestarts(id: String, maxRestarts: Int) {
        val limit = maxRestarts.coerceIn(1, 20)
        _instances.update { list ->
            list.map { if (it.id == id) it.copy(maxRestarts = limit) else it }
        }
        save()
    }

    /**
     * 目录名净化。
     *
     * 除了替换文件系统非法字符，还必须 `trim('.')`：`.` 与 `..` 不含任何会被替换的字符，
     * 原样传给 `File(root, name)` 会被解析成 root 自身 / root 的父目录（见 [createInstanceDir]）；
     * 顺带也避免生成 `.hidden` 这类隐藏目录。
     */
    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
            .trim()
            .trim('.')
            .ifBlank { "instance" }
}
