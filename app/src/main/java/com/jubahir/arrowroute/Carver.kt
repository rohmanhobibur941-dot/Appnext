package com.jubahir.arrowroute

import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Level builder that never leaves an empty cell.
 *
 * carve(): the silhouette is peeled from the outside in. Every arrow is cut out while its head still has a
 * clear line to the edge of the board (nothing of the remaining shape in front of it), so a removal order
 * always exists. A cut that would leave a lonely single cell is refused (or the cell is glued to the arrow's
 * tail), so every dot is covered. Arrows have 3+ dots (2 only if nothing else fits).
 *
 * harden(): flips arrows (head <-> tail) so fewer arrows are free at the start; every flip is checked with a
 * dependency graph, so the level stays solvable.
 */
internal class Carver(private val w: Int, private val h: Int, private val rnd: Random, private val straight: Float) {

    private val dxs = intArrayOf(0, 0, -1, 1)   // UP, DOWN, LEFT, RIGHT (same order as Dir)
    private val dys = intArrayOf(-1, 1, 0, 0)

    private fun dirIndex(a: Int, b: Int): Int {
        val dx = b % w - a % w
        val dy = b / w - a / w
        return when {
            dy == -1 -> 0
            dy == 1 -> 1
            dx == -1 -> 2
            else -> 3
        }
    }

    private fun rayCells(head: Int, d: Int): List<Int> {
        val out = ArrayList<Int>()
        var x = head % w + dxs[d]
        var y = head / w + dys[d]
        while (x in 0 until w && y in 0 until h) {
            out.add(y * w + x)
            x += dxs[d]
            y += dys[d]
        }
        return out
    }

    private fun selfBlock(path: List<Int>): Boolean {
        val d = dirIndex(path[path.size - 2], path[path.size - 1])
        val own = HashSet<Int>(path)
        for (c in rayCells(path[path.size - 1], d)) if (c in own) return true
        return false
    }

    private class Cand(val score: Float, val k: Int, val d: Int)

    fun carve(mask: BooleanArray, lmin: Int, lmax: Int, scale: Float): List<List<Int>>? {
        val n = w * h
        val nb = Array(n) { IntArray(0) }
        for (k in 0 until n) {
            if (!mask[k]) continue
            val x = k % w
            val y = k / w
            val l = ArrayList<Int>(4)
            for (d in 0..3) {
                val nx = x + dxs[d]
                val ny = y + dys[d]
                if (nx in 0 until w && ny in 0 until h && mask[ny * w + nx]) l.add(ny * w + nx)
            }
            nb[k] = l.toIntArray()
        }
        val inR = mask.copyOf()
        val used = BooleanArray(n)
        var left = 0
        for (b in mask) if (b) left++
        val paths = ArrayList<List<Int>>()

        fun isFree(c: Int) = inR[c] && !used[c]
        fun freeDeg(k: Int): Int {
            var c = 0
            for (m in nb[k]) if (isFree(m)) c++
            return c
        }
        fun lonely(path: List<Int>): HashSet<Int> {
            val out = HashSet<Int>()
            for (c in path) for (m in nb[c]) if (isFree(m) && freeDeg(m) == 0) out.add(m)
            return out
        }

        while (left > 0) {
            // heads on the surface: the extreme cell of every row / column (nothing of the shape in front of it)
            val cands = ArrayList<Cand>()
            fun addCand(k: Int, d: Int) {
                val prev = k - (dxs[d] + dys[d] * w)
                if (prev < 0 || prev >= n || !inR[prev]) return
                if (!nb[k].contains(prev)) return
                cands.add(Cand(freeDeg(k) + rnd.nextFloat() * 2.2f, k, d))
            }
            for (y in 0 until h) {
                var first = -1
                var last = -1
                for (x in 0 until w) if (inR[y * w + x]) {
                    if (first < 0) first = x
                    last = x
                }
                if (first >= 0) {
                    addCand(y * w + last, 3)
                    addCand(y * w + first, 2)
                }
            }
            for (x in 0 until w) {
                var top = -1
                var bottom = -1
                for (y in 0 until h) if (inR[y * w + x]) {
                    if (top < 0) top = y
                    bottom = y
                }
                if (top >= 0) {
                    addCand(top * w + x, 0)
                    addCand(bottom * w + x, 1)
                }
            }
            cands.sortBy { it.score }

            var placed = false
            for (minAccept in intArrayOf(3, 2)) {
                val limit = if (minAccept == 3) 40 else 14
                for (ci in 0 until minOf(limit, cands.size)) {
                    val c = cands[ci]
                    val k = c.k
                    val d = c.d
                    val prev = k - (dxs[d] + dys[d] * w)
                    val target = maxOf(3, ((lmin + rnd.nextInt(lmax - lmin + 1)) * scale).roundToInt())
                    val path = arrayListOf(k, prev)       // head first, grows towards the tail
                    used[k] = true
                    used[prev] = true
                    var lastStep = k - prev
                    while (path.size < target) {
                        val cur = path[path.size - 1]
                        val opts = ArrayList<Int>()
                        for (m in nb[cur]) if (isFree(m)) opts.add(m)
                        if (opts.isEmpty()) break
                        val nxt: Int
                        if (opts.size > 1 && rnd.nextFloat() < 0.5f) {
                            var mn = Int.MAX_VALUE
                            for (m in opts) mn = minOf(mn, freeDeg(m))
                            val best = opts.filter { freeDeg(it) == mn }
                            nxt = best[rnd.nextInt(best.size)]
                        } else {
                            val same = opts.firstOrNull { it - cur == lastStep }
                            nxt = if (same != null && rnd.nextFloat() < straight) same else opts[rnd.nextInt(opts.size)]
                        }
                        lastStep = nxt - cur
                        path.add(nxt)
                        used[nxt] = true
                    }
                    // cells that would be left all alone next to this arrow: glue them to its tail, else refuse
                    var ok = true
                    var guard = 0
                    while (true) {
                        val lo = lonely(path)
                        if (lo.isEmpty()) break
                        val t = nb[path[path.size - 1]].firstOrNull { it in lo }
                        if (t == null || guard >= 3) {
                            ok = false
                            break
                        }
                        path.add(t)
                        used[t] = true
                        guard++
                    }
                    if (ok && path.size >= minAccept) {
                        for (cell in path) {
                            inR[cell] = false
                            used[cell] = false
                        }
                        left -= path.size
                        paths.add(path.reversed())          // tail ... head
                        placed = true
                        break
                    }
                    for (cell in path) used[cell] = false
                }
                if (placed) break
            }
            if (!placed) return null
        }
        return paths
    }

    private fun acyclic(deps: Array<IntArray>): Boolean {
        val n = deps.size
        val indeg = IntArray(n) { deps[it].size }
        val cnt = IntArray(n)
        for (d in deps) for (j in d) cnt[j]++
        val start = IntArray(n + 1)
        for (i in 0 until n) start[i + 1] = start[i] + cnt[i]
        val fill = IntArray(n)
        val rev = IntArray(start[n])
        for (i in 0 until n) for (j in deps[i]) {
            rev[start[j] + fill[j]] = i
            fill[j]++
        }
        val stack = IntArray(n)
        var sp = 0
        for (i in 0 until n) if (indeg[i] == 0) stack[sp++] = i
        var seen = 0
        while (sp > 0) {
            val i = stack[--sp]
            seen++
            for (e in start[i] until start[i + 1]) {
                val u = rev[e]
                indeg[u]--
                if (indeg[u] == 0) stack[sp++] = u
            }
        }
        return seen == n
    }

    /** Flips arrows so that at most about `keep` arrows are free (unblocked) at the start. Null = not solvable. */
    fun harden(paths: List<List<Int>>, keep: Int): List<List<Int>>? {
        val n = paths.size
        val owner = IntArray(w * h) { -1 }
        for (i in 0 until n) for (c in paths[i]) owner[c] = i
        val opts = Array(n) { arrayOfNulls<IntArray>(2) }
        for (i in 0 until n) {
            for (o in 0..1) {
                val q = if (o == 0) paths[i] else paths[i].reversed()
                if (selfBlock(q)) continue
                val set = LinkedHashSet<Int>()
                for (c in rayCells(q[q.size - 1], dirIndex(q[q.size - 2], q[q.size - 1]))) if (owner[c] >= 0) set.add(owner[c])
                opts[i][o] = set.toIntArray()
            }
        }
        val cur = IntArray(n)
        val deps = Array(n) { IntArray(0) }
        for (i in 0 until n) deps[i] = opts[i][0] ?: return null
        if (!acyclic(deps)) return null
        var freeCount = 0
        for (d in deps) if (d.isEmpty()) freeCount++
        for (pass in 0 until 3) {
            if (freeCount <= keep) break
            val free = (0 until n).filter { deps[it].isEmpty() }.shuffled(rnd)
            for (i in free) {
                if (freeCount <= keep) break
                val other = 1 - cur[i]
                val od = opts[i][other]
                if (od != null && od.isNotEmpty()) {
                    val old = deps[i]
                    deps[i] = od
                    if (acyclic(deps)) {
                        cur[i] = other
                        freeCount--
                    } else {
                        deps[i] = old
                    }
                }
            }
        }
        return List(n) { if (cur[it] == 0) paths[it] else paths[it].reversed() }
    }
}
