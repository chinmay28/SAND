package com.sandvault.app.core.vault

/**
 * Which accounts a file's shards go to (`internal/vault/placement.go`,
 * `transfer.go`): the policy, the scheme and the selection, by the same rules.
 *
 * The one deliberate difference: the server offers every connected account,
 * the phone only those it can reach (a local folder on another machine, or a
 * backend the phone app has no client for, cannot take a part from here).
 */
object Placement {
    const val STRICT = "strict"
    const val REDUNDANT = "redundant"

    /** `spreadWidth`. */
    fun spreadWidth(available: Int, preferred: Int): Int {
        var want = (preferred + Scheme.ACCOUNTS_PER_GROUP - 1) / Scheme.ACCOUNTS_PER_GROUP * Scheme.ACCOUNTS_PER_GROUP
        if (want < 3) want = 3
        if (want > Erasure.MAX_SHARDS) want = Erasure.MAX_SHARDS
        if (want <= available) return want
        if (available < Scheme.ACCOUNTS_PER_GROUP) return available
        return widestFor(available)
    }

    fun widestFor(accounts: Int): Int {
        var widest = accounts / Scheme.ACCOUNTS_PER_GROUP * Scheme.ACCOUNTS_PER_GROUP
        if (widest > Erasure.MAX_SHARDS) widest = Erasure.MAX_SHARDS
        return if (widest < Scheme.ACCOUNTS_PER_GROUP) Scheme.ACCOUNTS_PER_GROUP else widest
    }

    /** `SelectAccounts`: the preferred ones first, then a seeded shuffle of the rest. */
    fun selectAccounts(available: List<String>, preferred: List<String>, wantIn: Int, seed: Long): List<String> {
        val connected = available.toSet()
        val chosen = ArrayList<String>()
        for (id in preferred) if (id in connected && id !in chosen) chosen += id
        val want = when {
            wantIn <= 0 -> spreadWidth(available.size, chosen.size)
            wantIn > available.size -> available.size
            else -> wantIn
        }
        if (chosen.size >= want) return chosen.subList(0, want).toList()
        val rest = available.filter { it !in chosen }.toMutableList()
        rest.shuffle(java.util.Random(seed xor -0x61c8864680b583ebL))
        for (id in rest) {
            if (chosen.size == want) break
            chosen += id
        }
        return chosen
    }

    /** `BuildPlan`: shard number → account, rotated by the seed; strict never doubles up. */
    fun buildPlan(ids: List<String>, policy: String, scheme: Scheme, seed: Long): Map<Int, String> {
        val n = ids.size
        require(n > 0) { "no cloud accounts to store this file on" }
        var shards = scheme.total
        if (policy != REDUNDANT) {
            require(n >= scheme.data) {
                "strict placement gives each account one shard, so $scheme needs at least ${scheme.data} of them " +
                    "to keep a file rebuildable (have $n) — connect or choose another account"
            }
            if (n < shards) shards = n
        }
        val offset = java.lang.Long.remainderUnsigned(seed, n.toLong()).toInt()
        return (1..shards).associateWith { i -> ids[(offset + i - 1) % n] }
    }

    /** `checkSpread`. */
    fun checkSpread(n: Int, scheme: Scheme): String? {
        scheme.check()?.let { return it }
        if (n > scheme.total) {
            return "$scheme has ${scheme.total} shards and $n accounts were chosen — ${n - scheme.total} of them would hold nothing, so either unpick them or cut wider"
        }
        return null
    }

    /** The accounts and code an upload uses, decided the way `snapshotTarget` and `planFor` decide it. */
    data class Target(val accounts: List<String>, val scheme: Scheme, val plan: Map<Int, String>)

    fun target(
        reachable: List<String>,
        chosen: List<String>,
        scheme: Scheme?,
        defaults: List<String>,
        defaultScheme: Scheme?,
        policy: String,
        seed: Long,
    ): Target {
        require(reachable.isNotEmpty()) { "connect at least one cloud account before uploading" }
        scheme?.check()?.let { throw IllegalArgumentException(it) }
        val preferred = chosen.ifEmpty { defaults.filter { it in reachable } }
        fun schemeFor(n: Int): Scheme {
            if (scheme != null) return scheme
            if (defaultScheme != null && defaultScheme.total == n) return defaultScheme
            return Scheme.forAccounts(n) ?: throw IllegalArgumentException(
                "$n clouds names no scheme on its own — choose a multiple of 3 (3, 6, 9, …), or say which code to cut with")
        }
        val accounts = if (preferred.isNotEmpty()) {
            val seen = HashSet<String>()
            for (id in preferred) {
                require(id in reachable) { "no reachable account with id $id" }
                require(seen.add(id)) { "an account is listed twice — every shard of a file goes to a different account" }
            }
            val against = scheme ?: defaultScheme?.takeIf { it.total == preferred.size }
            if (against != null) checkSpread(preferred.size, against)?.let { throw IllegalArgumentException(it) }
            else if (Scheme.forAccounts(preferred.size) == null) schemeFor(preferred.size)
            preferred
        } else {
            val width = scheme?.total ?: defaultScheme?.total ?: 0
            selectAccounts(reachable, emptyList(), width, seed)
        }
        val s = schemeFor(accounts.size)
        return Target(accounts, s, buildPlan(accounts, policy, s, seed))
    }
}
