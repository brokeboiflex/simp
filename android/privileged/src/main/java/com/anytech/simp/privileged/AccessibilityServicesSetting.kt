package com.anytech.simp.privileged

/**
 * Pure-JVM parser and mutator for `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`
 * (`pkg1/cls1:pkg2/.ShortCls`), preserving all unrelated accessibility services.
 */
object AccessibilityServicesSetting {
    data class UpdatedServices(
        val enabledServices: String,
        val accessibilityEnabled: Int,
    )

    @JvmStatic
    fun normalizeComponentClass(ownerPackage: String, rawClassName: String): String {
        val trimmed = rawClassName.trim()
        require(trimmed.isNotEmpty() && !trimmed.contains('/') && !trimmed.contains(':')) {
            "Invalid component class name: $rawClassName"
        }
        return if (trimmed.startsWith(".")) ownerPackage + trimmed else trimmed
    }

    @JvmStatic
    fun isServiceListed(
        flatColonList: String?,
        targetPackage: String,
        targetClassName: String,
    ): Boolean {
        if (flatColonList.isNullOrBlank()) return false
        val normalizedTargetClass = normalizeComponentClass(targetPackage, targetClassName)
        for (entry in flatColonList.split(':')) {
            val parsed = parseComponentEntry(entry) ?: continue
            if (parsed.first == targetPackage && parsed.second == normalizedTargetClass) {
                return true
            }
        }
        return false
    }

    @JvmStatic
    fun updateServicesList(
        flatColonList: String?,
        targetPackage: String,
        targetClassName: String,
        enabled: Boolean,
    ): UpdatedServices {
        val normalizedTargetClass = normalizeComponentClass(targetPackage, targetClassName)
        val preserved = ArrayList<String>()
        val seenCanonical = LinkedHashSet<String>()

        if (!flatColonList.isNullOrBlank()) {
            for (rawEntry in flatColonList.split(':')) {
                val trimmed = rawEntry.trim()
                if (trimmed.isEmpty()) continue
                val parsed = parseComponentEntry(trimmed)
                if (parsed == null) {
                    // Preserve unparseable OEM entries verbatim without duplicating them.
                    if (seenCanonical.add(trimmed)) {
                        preserved.add(trimmed)
                    }
                    continue
                }
                val (pkg, fullCls) = parsed
                if (pkg == targetPackage && fullCls == normalizedTargetClass) {
                    continue
                }
                val canonical = "$pkg/$fullCls"
                if (seenCanonical.add(canonical)) {
                    preserved.add(trimmed)
                }
            }
        }

        if (enabled) {
            val canonicalTarget = "$targetPackage/$normalizedTargetClass"
            if (seenCanonical.add(canonicalTarget)) {
                preserved.add(canonicalTarget)
            }
        }

        val joined = preserved.joinToString(":")
        val a11yEnabled = if (enabled || preserved.isNotEmpty()) 1 else 0
        return UpdatedServices(enabledServices = joined, accessibilityEnabled = a11yEnabled)
    }

    private fun parseComponentEntry(rawEntry: String): Pair<String, String>? {
        val trimmed = rawEntry.trim()
        if (trimmed.isEmpty()) return null
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash >= trimmed.length - 1 || trimmed.indexOf('/', slash + 1) >= 0) {
            return null
        }
        val pkg = trimmed.substring(0, slash)
        val rawCls = trimmed.substring(slash + 1)
        if (pkg.isEmpty() || rawCls.isEmpty()) return null
        val fullCls = if (rawCls.startsWith(".")) pkg + rawCls else rawCls
        return pkg to fullCls
    }
}
