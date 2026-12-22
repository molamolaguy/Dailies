package com.dailygames.hub

import java.util.Locale

/**
 * Element-hiding ("cosmetic") filters: hides ad slots, banners and empty ad containers that network
 * blocking leaves behind.
 *
 * - Simple generic selectors (`.ad-banner`, `#ad_slot`) are looked up on demand: the page reports
 *   the class/id names it actually contains and only matching rules are sent back. (Injecting all
 *   ~14k generic rules into every page would cost noticeable parse time.)
 * - Complex generic selectors (main frame only) plus every rule specific to the page's site are sent
 *   once per page.
 * - Site rules may exclude subdomains (`example.com,~m.example.com##.ad`); a rule with only
 *   exclusions (`~example.com##.ad`) applies everywhere else.
 * - `#@#` exceptions remove rules for the domains they name; `$generichide` / `$elemhide` sites get
 *   no generic / no hiding rules at all.
 */
class CosmeticFilters(
    genericLines: Sequence<String>,
    specificLines: Sequence<String>,
    exceptionLines: Sequence<String>,
    noHideLines: Sequence<String> = emptySequence()
) {
    private class SiteRule(val selector: String, val excluded: List<String>)

    private val simpleGeneric = HashSet<String>(16_384)
    private val complexGeneric = ArrayList<String>()
    /** Exclusion-only rules: generic, but not on the listed domains. Simple ones are token-indexed. */
    private val simpleGenericExcept = HashMap<String, MutableList<List<String>>>()
    private val complexGenericExcept = ArrayList<SiteRule>()
    private val specificByDomain = HashMap<String, MutableList<SiteRule>>()
    private val exceptionsByDomain = HashMap<String, MutableList<SiteRule>>()
    private val globalExceptions = HashSet<String>()
    private val globalExceptionExcludes = HashMap<String, MutableList<List<String>>>()
    private val noGeneric = HashSet<String>()
    private val noHide = HashSet<String>()
    private val wildcardSpecificByStem = HashMap<String, MutableList<SiteRule>>()
    private val wildcardExceptionsByStem = HashMap<String, MutableList<SiteRule>>()

    init {
        for (raw in genericLines) {
            val sel = raw.trim()
            if (sel.isEmpty()) continue
            if (isSimpleSelector(sel)) simpleGeneric.add(sel) else complexGeneric.add(sel)
        }
        for (raw in specificLines) {
            val tab = raw.indexOf('\t')
            if (tab <= 0) continue
            val sel = raw.substring(tab + 1).trim()
            if (sel.isEmpty()) continue
            val excluded = ArrayList<String>(0)
            val included = ArrayList<String>(2)
            parseDomainsSinglePass(raw, tab, included, excluded)
            if (included.isEmpty()) {
                if (excluded.isEmpty()) continue
                if (isSimpleSelector(sel)) simpleGenericExcept.getOrPut(sel) { ArrayList(1) }.add(excluded)
                else complexGenericExcept.add(SiteRule(sel, excluded))
                continue
            }
            val rule = SiteRule(sel, if (excluded.isEmpty()) emptyList() else excluded)
            for (d in included) {
                if (d.endsWith(".*")) {
                    val stem = d.substring(0, d.length - 2)
                    if (stem.isNotEmpty()) wildcardSpecificByStem.getOrPut(stem) { ArrayList(1) }.add(rule)
                } else {
                    specificByDomain.getOrPut(d) { ArrayList(2) }.add(rule)
                }
            }
        }
        for (raw in exceptionLines) {
            val tab = raw.indexOf('\t')
            if (tab <= 0) continue
            val sel = raw.substring(tab + 1).trim()
            if (sel.isEmpty()) continue
            val excluded = ArrayList<String>(0)
            val included = ArrayList<String>(2)
            parseDomainsSinglePass(raw, tab, included, excluded)
            if (included.isEmpty()) {
                if (excluded.isEmpty()) continue
                globalExceptionExcludes.getOrPut(sel) { ArrayList(1) }.add(excluded)
                continue
            }
            val exclList = if (excluded.isEmpty()) emptyList() else excluded
            val rule = SiteRule(sel, exclList)
            for (dom in included) {
                when {
                    dom == "*" && exclList.isEmpty() -> globalExceptions.add(sel)
                    dom == "*" -> globalExceptionExcludes.getOrPut(sel) { ArrayList(1) }.add(exclList)
                    dom.endsWith(".*") -> {
                        val stem = dom.substring(0, dom.length - 2)
                        if (stem.isNotEmpty()) wildcardExceptionsByStem.getOrPut(stem) { ArrayList(1) }.add(rule)
                    }
                    else -> exceptionsByDomain.getOrPut(dom) { ArrayList(2) }.add(rule)
                }
            }
        }
        for (raw in noHideLines) {
            val tab = raw.indexOf('\t')
            if (tab <= 0) continue
            val site = raw.substring(0, tab).trim().lowercase(Locale.US).trimEnd('.')
            if (site.isEmpty()) continue
            if (raw.substring(tab + 1).trim() == "all") noHide.add(site) else noGeneric.add(site)
        }
    }

    val ruleCount: Int
        get() = simpleGeneric.size + complexGeneric.size + simpleGenericExcept.size + complexGenericExcept.size +
            specificByDomain.values.sumOf { it.size } + wildcardSpecificByStem.values.sumOf { it.size }

    private fun parseDomainsSinglePass(
        raw: String,
        end: Int,
        included: MutableList<String>,
        excluded: MutableList<String>
    ) {
        var pos = 0
        while (pos <= end) {
            val comma = raw.indexOf(',', pos)
            val partEnd = if (comma < 0 || comma > end) end else comma
            val d = raw.substring(pos, partEnd).trim().lowercase(Locale.US).trimEnd('.')
            if (d.isNotEmpty()) {
                if (d.startsWith("~")) {
                    val sub = d.substring(1).trimEnd('.')
                    if (sub.isNotEmpty()) excluded.add(sub)
                } else {
                    included.add(d)
                }
            }
            if (comma < 0 || comma >= end) break
            pos = comma + 1
        }
    }

    private inline fun forEachEntityStem(host: String, suffix: String, fn: (String) -> Unit) {
        if (suffix.isEmpty() || host.length <= suffix.length + 1) return
        val beforeSuffix = host.length - suffix.length - 1
        if (host[beforeSuffix] != '.') return
        var pos = 0
        while (pos < beforeSuffix) {
            fn(host.substring(pos, beforeSuffix))
            val dot = host.indexOf('.', pos)
            if (dot < 0 || dot >= beforeSuffix) break
            pos = dot + 1
        }
    }

    private fun exceptionsFor(host: String, suffix: String): Set<String> {
        val out = HashSet<String>(globalExceptions)
        if (globalExceptionExcludes.isNotEmpty()) {
            for ((sel, exclLists) in globalExceptionExcludes) {
                if (exclLists.any { !excludedHere(host, it) }) out.add(sel)
            }
        }
        forEachDomainSuffix(host) { d ->
            exceptionsByDomain[d]?.forEach { r ->
                if (!excludedHere(host, r.excluded)) out.add(r.selector)
            }
        }
        if (wildcardExceptionsByStem.isNotEmpty() && suffix.isNotEmpty()) {
            forEachEntityStem(host, suffix) { stem ->
                wildcardExceptionsByStem[stem]?.forEach { r ->
                    if (!excludedHere(host, r.excluded)) out.add(r.selector)
                }
            }
        }
        return out
    }

    private fun anySuffixIn(host: String, set: Set<String>): Boolean {
        if (set.isEmpty()) return false
        var hit = false
        forEachDomainSuffix(host) { if (it in set) hit = true }
        return hit
    }

    private fun excludedHere(host: String, excluded: List<String>): Boolean =
        excluded.isNotEmpty() && excluded.any { AdBlockEngine.domainMatches(host, it) }

    /** CSS sent when a page starts: complex generic rules (if [includeComplexGeneric]) + rules for this site. */
    fun pageCss(host: String, includeComplexGeneric: Boolean = true): String {
        val h = host.lowercase(Locale.US).trimEnd('.')
        if (h.isEmpty() || anySuffixIn(h, noHide)) return ""
        val suffix = if (wildcardSpecificByStem.isNotEmpty() || wildcardExceptionsByStem.isNotEmpty()) {
            PublicSuffix.publicSuffixOf(h)
        } else {
            ""
        }
        val generic = includeComplexGeneric && !anySuffixIn(h, noGeneric)
        val except = exceptionsFor(h, suffix)
        val sb = StringBuilder()
        if (generic) {
            for (sel in complexGeneric) if (sel !in except) appendRule(sb, sel)
            for (r in complexGenericExcept) if (r.selector !in except && !excludedHere(h, r.excluded)) appendRule(sb, r.selector)
        }
        val added = HashSet<String>()
        forEachDomainSuffix(h) { d ->
            specificByDomain[d]?.forEach { r ->
                if (r.selector !in except && !excludedHere(h, r.excluded) && added.add(r.selector)) appendRule(sb, r.selector)
            }
        }
        if (wildcardSpecificByStem.isNotEmpty() && suffix.isNotEmpty()) {
            forEachEntityStem(h, suffix) { stem ->
                wildcardSpecificByStem[stem]?.forEach { r ->
                    if (r.selector !in except && !excludedHere(h, r.excluded) && added.add(r.selector)) {
                        appendRule(sb, r.selector)
                    }
                }
            }
        }
        return sb.toString()
    }

    /** CSS for the `.class` / `#id` tokens a page reported (only those with a generic hiding rule). */
    fun cssForTokens(host: String, tokens: Collection<String>): String {
        if (tokens.isEmpty()) return ""
        val h = host.lowercase(Locale.US).trimEnd('.')
        if (h.isEmpty() || anySuffixIn(h, noHide) || anySuffixIn(h, noGeneric)) return ""
        val suffix = if (wildcardExceptionsByStem.isNotEmpty()) PublicSuffix.publicSuffixOf(h) else ""
        val except = exceptionsFor(h, suffix)
        val sb = StringBuilder()
        for (t in tokens) {
            if (t in except || !isSimpleSelector(t)) continue
            val hit = t in simpleGeneric ||
                simpleGenericExcept[t]?.any { excl -> !excludedHere(h, excl) } == true
            if (hit) appendRule(sb, t)
        }
        return sb.toString()
    }

    private fun appendRule(sb: StringBuilder, sel: String) {
        // One rule per selector: an invalid selector then only drops itself, not its neighbours.
        sb.append(sel).append("{display:none!important}\n")
    }

    companion object {
        /** Zero-allocation match for `^[.#][A-Za-z_][A-Za-z0-9_-]*$`. */
        private fun isSimpleSelector(s: String): Boolean {
            if (s.length < 2) return false
            val c0 = s[0]
            if (c0 != '.' && c0 != '#') return false
            val c1 = s[1]
            if (!((c1 in 'A'..'Z') || (c1 in 'a'..'z') || c1 == '_')) return false
            for (i in 2 until s.length) {
                val c = s[i]
                if (!((c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '_' || c == '-')) return false
            }
            return true
        }

        fun forEachDomainSuffix(host: String, fn: (String) -> Unit) {
            var h = host.lowercase(Locale.US).trimEnd('.')
            if (h.isEmpty()) return
            while (true) {
                fn(h)
                val dot = h.indexOf('.')
                if (dot < 0 || h.indexOf('.', dot + 1) < 0) return
                h = h.substring(dot + 1)
            }
        }
    }
}
