package com.netease.lite.data

/**
 * LocalIndex 的纯内存状态。索引、URI 引用与 mtime 只在 [lock] 下访问；所有外部查询、
 * JSON 编码和持久化都在状态锁外。E 必须是不可变记录，两个转换函数只做内存操作。
 *
 * URI 状态和索引记录分别以对象身份作凭证：同一 URI 被重新 adopt 也会更换 URI 状态，
 * remove/forget 后再加回相同记录也会更换索引记录，因而慢查询不能通过 ABA 交错回填旧值。
 */
internal class LocalIndexState<E>(
    private val uriOf: (E) -> String,
    private val scannedEntry: (uri: String, previous: E?) -> E,
) {
    private class Record<E>(val entry: E)
    private class UriState(var references: Int, var mtime: Long? = null)
    private data class MtimeRead<E>(
        val id: Long,
        val record: Record<E>,
        val uri: String,
        val state: UriState,
    )

    internal class ScanToken internal constructor(internal val treeUri: String, internal val order: Long) {
        internal val touchedIds = HashSet<Long>()
    }

    data class Snapshot<E>(
        val revision: Long,
        val entries: Map<Long, E>,
        val dirs: List<String>,
        val treeUri: String,
    )

    private val lock = Any()
    private val records = LinkedHashMap<Long, Record<E>>()
    // 仅保留仍被索引引用的 URI；移除最后一条引用时连同 mtime 和查询凭证一起释放。
    private val uris = HashMap<String, UriState>()
    private val scans = HashSet<ScanToken>()
    private var nextScanOrder = 0L
    private var directories: List<String> = emptyList()
    private var treeUri = ""
    private var revision = 0L

    // 与状态锁分开：慢编码不阻塞读取/登记；已编码旧快照也不能晚于新快照落盘。
    private val saveLock = Any()
    private var savedRevision = -1L

    val count: Int get() = synchronized(lock) { records.size }
    val dirs: List<String> get() = synchronized(lock) { directories.toList() }
    fun has(id: Long): Boolean = synchronized(lock) { records.containsKey(id) }
    fun entry(id: Long): E? = synchronized(lock) { records[id]?.entry }
    fun ids(): Set<Long> = synchronized(lock) { records.keys.toSet() }

    /** 仅在 LocalIndex 构造期间调用；解析 preferences 本身在此方法之外。 */
    fun restore(entries: Map<Long, E>, initialTreeUri: String) = synchronized(lock) {
        records.clear()
        uris.clear()
        scans.clear()
        for ((id, entry) in entries) putLocked(id, entry)
        treeUri = initialTreeUri
        directories = initialTreeUri.takeIf { it.isNotEmpty() }?.let { listOf(it) } ?: emptyList()
        revision++
    }

    fun snapshot(): Snapshot<E> = synchronized(lock) {
        Snapshot(revision, records.mapValuesTo(LinkedHashMap()) { it.value.entry }, directories.toList(), treeUri)
    }

    fun <T> save(encode: (Snapshot<E>) -> T, persist: (encoded: T, treeUri: String) -> Unit) {
        val snapshot = snapshot()
        val encoded = encode(snapshot)
        synchronized(saveLock) {
            if (snapshot.revision <= savedRevision) return
            persist(encoded, snapshot.treeUri)
            savedRevision = snapshot.revision
        }
    }

    fun adopt(id: Long, entry: E) = synchronized(lock) {
        touchLocked(id)
        putLocked(id, entry)
        val uri = uriOf(entry)
        // 下载可能原地覆写同一 URI：保留引用数，但让缓存和所有在途查询一起失效。
        uris[uri] = UriState(uris.getValue(uri).references)
        revision++
    }

    fun remove(id: Long): Boolean = synchronized(lock) {
        // 即使此刻没有记录，进行中的扫描也不能再把用户刚删除的 id 添回来。
        touchLocked(id)
        if (!removeLocked(id)) return@synchronized false
        revision++
        true
    }

    fun forget() = synchronized(lock) {
        records.clear()
        uris.clear()
        scans.clear() // 忘记操作之前开始的扫描，完成后也不能重新登记目录/文件。
        directories = emptyList()
        treeUri = ""
        revision++
    }

    fun prune(exists: (String) -> Boolean): Boolean {
        val before = synchronized(lock) {
            records.map { (id, record) ->
                val uri = uriOf(record.entry)
                MtimeRead(id, record, uri, uris.getValue(uri))
            }
        }
        val dead = before.filter { !exists(it.uri) } // SAF 查询在锁外。
        return synchronized(lock) {
            var changed = false
            for (read in dead) {
                if (records[read.id] !== read.record || uris[read.uri] !== read.state) continue
                removeLocked(read.id)
                touchLocked(read.id)
                changed = true
            }
            if (changed) revision++
            changed
        }
    }

    fun lastModifiedOf(uri: String, query: (String) -> Long): Long {
        val state = synchronized(lock) { uris[uri] }
        // 索引之外的 URI 不查询也不缓存；删除后的直接调用不得读取孤儿文件。
        if (state == null) return 0L
        return readMtime(uri, state, query)
    }

    fun lastModifiedMap(ids: Collection<Long>, query: (String) -> Long): Map<Long, Long> {
        val reads = synchronized(lock) {
            ids.mapNotNull { id ->
                val record = records[id] ?: return@mapNotNull null
                val uri = uriOf(record.entry)
                MtimeRead(id, record, uri, uris.getValue(uri))
            }
        }
        val times = reads.map { readMtime(it.uri, it.state, query) }
        return synchronized(lock) {
            val out = HashMap<Long, Long>(reads.size)
            for ((i, read) in reads.withIndex()) {
                // 查询期间的 remove/forget/scan/adopt（包括相同 URI）使旧结果失效。
                if (records[read.id] === read.record && uris[read.uri] === read.state) {
                    out[read.id] = times[i]
                }
            }
            out
        }
    }

    fun beginScan(treeUri: String): ScanToken = synchronized(lock) {
        ScanToken(treeUri, ++nextScanOrder).also { scans.add(it) }
    }

    fun cancelScan(token: ScanToken) {
        synchronized(lock) { scans.remove(token) }
    }

    /** 仅在未被 forget 取消时合并；扫描期间变更过的 id 保留较新的登记/删除结果。 */
    fun finishScan(token: ScanToken, hit: Map<Long, String>): Boolean = synchronized(lock) {
        if (!scans.remove(token)) return@synchronized false
        // 同目录的较新扫描已经完成后，旧扫描连尚未登记的 hit 也不得再提交。
        scans.removeAll { it.treeUri == token.treeUri && it.order < token.order }
        val scannedTreeUri = token.treeUri
        val prefix = "$scannedTreeUri/"
        val dead = records.filter { (id, record) ->
            id !in token.touchedIds && id !in hit && uriOf(record.entry).startsWith(prefix)
        }.keys.toList()
        for (id in dead) {
            removeLocked(id)
            touchLocked(id, token)
        }
        for ((id, uri) in hit) {
            if (id in token.touchedIds) continue
            val old = records[id]?.entry
            val entry = scannedEntry(uri, old)
            if (old == entry) continue
            // 扫描只认文件、不覆写文件；仍被其他记录引用的 URI 保留有效 mtime。
            putLocked(id, entry)
            touchLocked(id, token)
        }
        if (scannedTreeUri !in directories) directories = directories + scannedTreeUri
        treeUri = scannedTreeUri
        revision++
        true
    }

    private fun readMtime(uri: String, state: UriState, query: (String) -> Long): Long {
        synchronized(lock) {
            if (uris[uri] !== state) return 0L
            state.mtime?.let { return it }
        }
        val time = try { query(uri) } catch (_: Exception) { return 0L }
        return synchronized(lock) {
            if (uris[uri] !== state) return@synchronized 0L
            // 0 也缓存；同一代 URI 的并行查询沿用第一个已提交值。
            state.mtime ?: time.also { state.mtime = it }
        }
    }

    // 以下 Locked 方法仅从 synchronized(lock) 中调用。
    private fun putLocked(id: Long, entry: E) {
        val uri = uriOf(entry)
        val oldUri = records[id]?.entry?.let(uriOf)
        if (oldUri != uri) {
            oldUri?.let(::releaseUriLocked)
            uris.getOrPut(uri) { UriState(0) }.references++
        }
        records[id] = Record(entry)
    }

    private fun removeLocked(id: Long): Boolean {
        val record = records.remove(id) ?: return false
        releaseUriLocked(uriOf(record.entry))
        return true
    }

    private fun releaseUriLocked(uri: String) {
        val state = uris.getValue(uri)
        if (--state.references == 0) uris.remove(uri)
    }

    private fun touchLocked(id: Long, sourceScan: ScanToken? = null) {
        for (scan in scans) {
            // 同树扫描按开始顺序取新结果；adopt/remove/prune 和其他树变更仍优先保留。
            if (sourceScan != null && scan.treeUri == sourceScan.treeUri && scan.order > sourceScan.order) continue
            scan.touchedIds.add(id)
        }
    }
}
