package com.onyx.browser.automation

/**
 * Which recurring data groups a script needs, so the script screen can tick them for the person (and tuck the rest away).
 * A group matches a pool ("email", "referralcode") by its name, or because its entries are of that type.
 */
object DataGroupSuggester {

    /** The data pools the fields of [steps] draw from ("dob" for the day / month / year of one date). Ticks, choices and fixed texts need none. */
    fun neededPools(steps: List<RecordedStep>): List<String> {
        val out = linkedSetOf<String>()
        for (st in steps) {
            if (st.kind != StepKind.Field || st.customValue.isNotBlank()) continue
            val (base, ord) = VaultRepository.splitOrdinal(st.fieldType)
            if (base.endsWith("checkbox") || base == "choice" || base == "otp" || base.isBlank()) continue
            val b = if (base == "dobyear" || base == "dobmonth" || base == "dobday") "dob" else base
            out.add(if (ord > 1) b + ord else b)
        }
        return out.toList()
    }

    /** Does [group] hold the values of pool [key]? The name decides first ("referral code" = referralcode, "emails" = email), then the entries. */
    fun matches(group: VaultGroup, key: String): Boolean {
        val base = VaultRepository.splitOrdinal(key).first
        val gk = VaultRepository.slotKey(group.name)
        if (gk == key || VaultRepository.splitOrdinal(group.name).first == base && VaultRepository.splitOrdinal(group.name).second <= 1 && key == base) return true
        if (VaultRepository.similarKey(gk, listOf(key)) != null) return true
        val loose = group.name.lowercase().replace(Regex("[^a-z]"), "")
        if (base.length >= 4 && (loose == base + "s" || loose == base)) return true
        return group.entries.asSequence().take(60).any { VaultRepository.slotKey(VaultRepository.effectiveType(it, group.name)) == key }
    }

    /** Every group that could serve some pool of the script, in the order the groups were made. */
    fun relevant(steps: List<RecordedStep>, groups: List<VaultGroup>): Set<String> {
        val pools = neededPools(steps)
        return groups.filter { g -> pools.any { matches(g, it) } }.map { it.name }.toSet()
    }

    /**
     * One group per pool. Groups with similar names that fit the same pool: the one not already ticked for another pool,
     * and if every one of them is, the most recently made.
     */
    fun suggest(steps: List<RecordedStep>, groups: List<VaultGroup>): Set<String> {
        val chosen = linkedSetOf<String>()
        for (key in neededPools(steps)) {
            val fit = groups.filter { matches(it, key) }
            if (fit.isEmpty()) continue
            // a group named exactly like the pool comes first, then groups that only hold entries of it
            val exact = fit.filter { VaultRepository.slotKey(it.name) == key }
            val pool = if (exact.isNotEmpty()) exact else fit
            if (pool.any { it.name in chosen }) continue   // an earlier pool's group already serves this pool too
            val fresh = pool.filter { it.name !in chosen && it.unusedCount > 0 }
            chosen.add((fresh.lastOrNull() ?: pool.last()).name)
        }
        return chosen
    }
}
