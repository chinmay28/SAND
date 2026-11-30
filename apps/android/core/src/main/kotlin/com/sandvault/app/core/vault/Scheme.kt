package com.sandvault.app.core.vault

/**
 * A k-of-n code (`archive.Scheme`): [data] shards rebuild a chunk, [total]
 * are made. The rules are the Go ones: k >= 2 (one data shard would be a
 * whole copy on an account), n <= 255, and with no scheme named, accounts
 * come in groups of three and two thirds of the shards rebuild.
 */
data class Scheme(val data: Int, val total: Int) {
    override fun toString() = "$data-of-$total"

    val tolerance: Int get() = total - data

    /** `Scheme.Check`. */
    fun check(): String? = when {
        data < MIN_DATA -> "$this is not a scheme SAND writes — a file has to take at least $MIN_DATA shards to rebuild, or a single account would hold the whole of it"
        total < data -> "$this is not a scheme SAND writes — it needs more shards to rebuild than it makes"
        total > Erasure.MAX_SHARDS -> "$this is not a scheme SAND writes — a shard number counts to ${Erasure.MAX_SHARDS}"
        else -> null
    }

    val valid: Boolean get() = check() == null

    companion object {
        const val ACCOUNTS_PER_GROUP = 3
        const val DATA_PER_GROUP = 2
        const val MIN_DATA = 2

        val DEFAULT = Scheme(2, 3)
        val LEGACY = Scheme(2, 3)

        /** `archive.ParseScheme`: "k-of-n". */
        fun parse(text: String): Scheme? {
            val t = text.trim().lowercase()
            val i = t.indexOf("-of-")
            if (i < 0) return null
            val k = t.substring(0, i).trim().toIntOrNull() ?: return null
            val n = t.substring(i + 4).trim().toIntOrNull() ?: return null
            return Scheme(k, n).takeIf { it.valid }
        }

        fun forGroups(groups: Int) = Scheme(DATA_PER_GROUP * groups, ACCOUNTS_PER_GROUP * groups)

        /**
         * `vault.SchemeFor`: one or two accounts take 2-of-3 with what fits,
         * a multiple of three takes 2m-of-3m, anything else names no scheme.
         */
        fun forAccounts(accounts: Int): Scheme? = when {
            accounts in 1 until ACCOUNTS_PER_GROUP -> DEFAULT
            accounts <= 0 -> null
            accounts % ACCOUNTS_PER_GROUP != 0 -> null
            accounts > Erasure.MAX_SHARDS -> null
            else -> forGroups(accounts / ACCOUNTS_PER_GROUP)
        }

        /** The k-of-n a person might pick for [accounts] chosen accounts: the default family first. */
        fun choicesFor(accounts: Int): List<Scheme> {
            if (accounts <= 0) return emptyList()
            val out = linkedSetOf<Scheme>()
            forAccounts(accounts)?.let { out += it }
            if (accounts >= ACCOUNTS_PER_GROUP) {
                for (k in MIN_DATA until accounts) out += Scheme(k, accounts)
            } else {
                out += DEFAULT
            }
            return out.toList()
        }
    }
}
