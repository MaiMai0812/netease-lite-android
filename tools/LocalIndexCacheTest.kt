package com.netease.lite.data

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

// Lightweight deterministic regression checks for LocalIndex's shared index/mtime state.
// Compile this file with app/src/main/java/com/netease/lite/data/MtimeCache.kt.

private data class TestEntry(val uri: String, val quality: String = "")

private fun test(name: String, condition: Boolean) {
    check(condition) { "FAIL: $name" }
    println("PASS: $name")
}

private fun <T> async(name: String, action: () -> T): FutureTask<T> {
    val task = FutureTask(Callable { action() })
    thread(name = name, isDaemon = true) { task.run() }
    return task
}

private fun <T> FutureTask<T>.result(): T = get(5, TimeUnit.SECONDS)

private fun newState(): LocalIndexState<TestEntry> = LocalIndexState(
    uriOf = { it.uri },
    scannedEntry = { uri, previous -> TestEntry(uri, previous?.quality ?: "") },
)

private fun testMtimeReadCannotResurrectOrphan(): Unit {
    val state = newState()
    state.adopt(7L, TestEntry("content://same"))
    val queryStarted = CountDownLatch(1)
    val releaseQuery = CountDownLatch(1)
    val worker = async("mtime-regression") {
        state.lastModifiedMap(listOf(7L)) {
            queryStarted.countDown()
            check(releaseQuery.await(5, TimeUnit.SECONDS))
            11L
        }
    }
    check(queryStarted.await(5, TimeUnit.SECONDS))
    val mutation = async("index-mutation") {
        state.remove(7L)
        state.adopt(7L, TestEntry("content://same", "lossless"))
    }
    val didMutateDuringQuery = try {
        mutation.get(2, TimeUnit.SECONDS)
        true
    } catch (_: TimeoutException) {
        false
    } finally {
        releaseQuery.countDown()
    }
    mutation.result()
    test("index mutation can finish while mtime IO is blocked", didMutateDuringQuery)
    test("in-flight mtime cannot resurrect removed/re-adopted URI", worker.result().isEmpty())

    val calls = AtomicInteger(0)
    val fresh = state.lastModifiedMap(listOf(7L)) {
        calls.incrementAndGet()
        22L
    }
    test("re-adopted URI accepts a fresh mtime query", fresh == mapOf(7L to 22L) && calls.get() == 1)
}

private fun testScanDoesNotRestoreOrphans(): Unit {
    val state = newState()
    state.adopt(1L, TestEntry("tree/old", "lossless"))
    state.adopt(2L, TestEntry("tree/remove"))
    val scan = state.beginScan("tree")
    // This is a newer download and must win over the slow scan result.
    state.adopt(1L, TestEntry("download/new", "exhigh"))
    // A user deletion during scan must not be re-added by its old hit.
    state.remove(2L)
    val accepted = state.finishScan(
        scan,
        mapOf(1L to "tree/scanned", 2L to "tree/reappeared", 3L to "tree/new"),
    )
    test("scan merge completes", accepted)
    test("scan preserves newer adopt", state.entry(1L) == TestEntry("download/new", "exhigh"))
    test("scan does not resurrect deleted orphan", state.entry(2L) == null)
    test("scan keeps an actually matched new entry", state.entry(3L) == TestEntry("tree/new"))

    val forgottenScan = state.beginScan("tree")
    state.forget()
    test("forget cancels in-flight scan", !state.finishScan(forgottenScan, mapOf(4L to "tree/late")))
    test("forget leaves no orphan entries", state.ids().isEmpty())
}

private fun testScanRetainsValidMtime(): Unit {
    val state = newState()
    state.adopt(9L, TestEntry("tree/shared", "lossless"))
    val calls = AtomicInteger(0)
    test("initial URI mtime is cached", state.lastModifiedMap(listOf(9L)) {
        calls.incrementAndGet()
        88L
    } == mapOf(9L to 88L))
    val scan = state.beginScan("tree")
    state.finishScan(scan, mapOf(9L to "tree/shared"))
    val retained = state.lastModifiedMap(listOf(9L)) {
        calls.incrementAndGet()
        99L
    }
    test("same valid URI keeps quality and cached mtime after scan", state.entry(9L) == TestEntry("tree/shared", "lossless") && retained == mapOf(9L to 88L) && calls.get() == 1)
    test("orphan URI does not trigger resolver query", state.lastModifiedOf("content://orphan") {
        calls.incrementAndGet()
        100L
    } == 0L && calls.get() == 1)
}

private fun testInvalidationsAndSharedUris(): Unit {
    val state = newState()
    state.restore(mapOf(1L to TestEntry("tree/shared"), 2L to TestEntry("tree/shared")), "tree")
    var calls = 0
    test("zero mtime is a valid cached value", state.lastModifiedOf("tree/shared") { calls++; 0L } == 0L && state.lastModifiedOf("tree/shared") { calls++; 99L } == 0L && calls == 1)
    state.remove(1L)
    test("removing one shared URI reference retains its valid mtime", state.lastModifiedMap(listOf(2L)) { calls++; 99L } == mapOf(2L to 0L) && calls == 1)
    state.adopt(2L, TestEntry("tree/shared"))
    test("same-URI download invalidates the old cached value", state.lastModifiedOf("tree/shared") { calls++; 33L } == 33L && calls == 2)
    state.adopt(2L, TestEntry("tree/shared"))
    val replaced = state.lastModifiedMap(listOf(2L)) {
        state.adopt(2L, TestEntry("tree/new"))
        44L
    }
    test("mtime result is discarded after URI replacement", replaced.isEmpty())
    test("replacement URI queries a fresh mtime", state.lastModifiedOf("tree/new") { 55L } == 55L)
    state.adopt(2L, TestEntry("tree/new"))
    val forgotten = state.lastModifiedMap(listOf(2L)) {
        state.forget()
        66L
    }
    test("mtime result is discarded after forget", forgotten.isEmpty() && state.count == 0)
}

private fun testPruneRechecksRecord(): Unit {
    val state = newState()
    state.adopt(1L, TestEntry("content://same"))
    val pruned = state.prune {
        // Even equal URI/quality is a newer download and must survive an older exists=false.
        state.adopt(1L, TestEntry("content://same"))
        false
    }
    test("prune does not remove a newer same-URI download", !pruned && state.has(1L))
    test("prune removes an unchanged missing entry", state.prune { false } && !state.has(1L))
    state.restore(mapOf(1L to TestEntry("content://shared"), 2L to TestEntry("content://shared")), "")
    val sharedPruned = state.prune {
        state.adopt(2L, TestEntry("content://shared"))
        false
    }
    test("prune rejects stale existence result after shared URI rewrite", !sharedPruned && state.ids() == setOf(1L, 2L))
}

private fun testScanRechecksTouchedIds(): Unit {
    val state = newState()
    state.adopt(1L, TestEntry("tree/missing"))
    state.adopt(2L, TestEntry("other/keep", "higher"))
    val scan = state.beginScan("tree")
    state.remove(3L) // deletion of an id which the scan has found but not yet committed
    state.finishScan(scan, mapOf(3L to "tree/late", 4L to "tree/new"))
    test("scan drops same-tree unmatched entries only", !state.has(1L) && state.entry(2L) == TestEntry("other/keep", "higher"))
    test("remove of absent id suppresses its in-flight scan hit", !state.has(3L) && state.has(4L))
    val oldScan = state.beginScan("tree")
    val newScan = state.beginScan("tree")
    state.finishScan(newScan, mapOf(5L to "tree/from-new"))
    val staleAccepted = state.finishScan(oldScan, mapOf(5L to "tree/from-old", 4L to "tree/resurrected", 99L to "tree/never-registered"))
    test("overlapping old scan cannot overwrite new scan or revive removed hit", !staleAccepted && state.entry(5L) == TestEntry("tree/from-new") && !state.has(4L))
    test("superseded scan cannot insert a previously unregistered orphan", !state.has(99L))
    val earlier = state.beginScan("tree")
    val later = state.beginScan("tree")
    state.finishScan(earlier, mapOf(8L to "tree/old-hit"))
    state.finishScan(later, mapOf(8L to "tree/latest-hit"))
    test("newer same-tree scan also wins when older scan finishes first", state.entry(8L) == TestEntry("tree/latest-hit"))
}

private fun testOlderSaveCannotWin(): Unit {
    val state = newState()
    state.adopt(1L, TestEntry("content://old"))
    val oldEncodingStarted = CountDownLatch(1)
    val releaseOldEncoding = CountDownLatch(1)
    val saved = java.util.Collections.synchronizedList(mutableListOf<String>())
    val oldSave = async("old-save") {
        state.save(
            encode = { snapshot ->
                oldEncodingStarted.countDown()
                check(releaseOldEncoding.await(5, TimeUnit.SECONDS))
                snapshot.entries.values.joinToString { it.uri }
            },
            persist = { json, _ -> saved += json },
        )
    }
    check(oldEncodingStarted.await(5, TimeUnit.SECONDS))
    val newSave = async("new-save") {
        state.adopt(1L, TestEntry("content://new"))
        state.save(
            encode = { snapshot -> snapshot.entries.values.joinToString { it.uri } },
            persist = { json, _ -> saved += json },
        )
    }
    val savedDuringOldEncoding = try {
        newSave.get(2, TimeUnit.SECONDS)
        true
    } catch (_: TimeoutException) {
        false
    } finally {
        releaseOldEncoding.countDown()
    }
    oldSave.result()
    newSave.result()
    test("JSON encoding holds neither state nor persistence lock", savedDuringOldEncoding)
    test("new save persists and old snapshot cannot overwrite it", saved == listOf("content://new"))
}

private fun testConcurrentStateAccess(): Unit {
    val state = newState()
    val start = CountDownLatch(1)
    val workers = (0 until 4).map { workerId ->
        async("state-$workerId") {
            check(start.await(5, TimeUnit.SECONDS))
            repeat(300) { i ->
                val id = (i + workerId) % 20L
                state.adopt(id, TestEntry("content://$id", if (i % 2 == 0) "" else "higher"))
                state.lastModifiedMap(state.ids()) { 1L }
                state.count
                state.entry(id)
                state.dirs
                if (i % 3 == 0) state.remove(id)
                if (i % 10 == 0) {
                    val scan = state.beginScan("content://tree")
                    state.finishScan(scan, mapOf(100L + workerId to "content://tree/$workerId"))
                    state.save(encode = { it.entries.size }, persist = { _, _ -> })
                }
            }
        }
    }
    start.countDown()
    workers.forEach { it.result() }
    test("parallel index/mtime/scan/save access has no iteration exception", true)
}

fun main() {
    testMtimeReadCannotResurrectOrphan()
    testScanDoesNotRestoreOrphans()
    testScanRetainsValidMtime()
    testInvalidationsAndSharedUris()
    testPruneRechecksRecord()
    testScanRechecksTouchedIds()
    testOlderSaveCannotWin()
    testConcurrentStateAccess()
    println("ALL PASS")
}
