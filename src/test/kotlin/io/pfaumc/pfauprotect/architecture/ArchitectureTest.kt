package io.pfaumc.pfauprotect.architecture

import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaFieldAccess
import com.tngtech.archunit.core.domain.JavaMethodCall
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.library.freeze.FreezingArchRule
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.exists

/**
 * Architecture lint over the plugin's classes and sources. Baseline policy: existing violations are frozen
 * (ArchUnit stores for bytecode rules, allow files for source scans), a new one fails, a stale entry fails too,
 * so the baseline only shrinks. Fix findings by making dependencies one-way, hiding state behind a narrow
 * interface, splitting by concern.
 */
class ArchitectureTest {
    private val root = Path(requireNotNull(System.getProperty("arch.root")) { "arch.root is set by Gradle" })
    private val update = System.getProperty("arch.update") != null

    init {
        // The test JVM runs in build/test-work, so the store path cannot be relative in archunit.properties.
        System.setProperty("archunit.freeze.store.default.path", root.resolve("config/archunit/store").toString())
        if (update) {
            // Initial freeze or removal of fixed entries only; the policy forbids using this to add entries.
            System.setProperty("archunit.freeze.store.default.allowStoreCreation", "true")
            System.setProperty("archunit.freeze.refreeze", "true")
            System.setProperty("archunit.freeze.store.default.allowStoreUpdate", "true")
        }
    }

    private val classes: JavaClasses by lazy {
        ClassFileImporter().importPaths(root.resolve("build/classes/kotlin/main"))
    }

    @Test
    fun packagesAreFreeOfCycles() {
        // One stable line per package edge that lies on a cycle. ArchUnit's own beFreeOfCycles lists every
        // class-level path of every cycle, which is huge here and not reproducible between runs.
        val prefix = commonPackage(classes)

        fun slice(javaClass: JavaClass) =
            javaClass.packageName.removePrefix(prefix).trimStart('.').substringBefore('.').ifEmpty { "(root)" }
        val edges =
            classes.flatMap { from -> from.directDependenciesFromSelf.map { slice(from) to it.targetClass } }
                .filter { (_, target) -> classes.contain(target.name) }
                .map { (from, target) -> from to slice(target) }
                .filter { (from, to) -> from != to }
                .toSet()

        fun reaches(from: String, to: String): Boolean {
            val seen = mutableSetOf(from)
            val queue = ArrayDeque(listOf(from))
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                if (current == to) return true
                edges.filter { it.first == current && seen.add(it.second) }.forEach { queue.add(it.second) }
            }
            return false
        }
        val onCycle = edges.filter { (from, to) -> reaches(to, from) }.map { (from, to) -> "$from -> $to" }.sorted()
        val condition =
            object : ArchCondition<JavaClass>("not lie on a package cycle") {
                override fun check(item: JavaClass, events: ConditionEvents) = Unit

                override fun finish(events: ConditionEvents) {
                    onCycle.forEach { events.add(SimpleConditionEvent.violated(it, it)) }
                }
            }
        frozen("package dependencies must be free of cycles", classes().should(condition))
    }

    @Test
    fun noFieldLeakIntoOtherPackages() {
        val condition =
            object : ArchCondition<JavaClass>("not write state of non-DTO classes from other packages") {
                override fun check(item: JavaClass, events: ConditionEvents) {
                    item.accessesFromSelf
                        .filter { leaksState(it, classes) }
                        .forEach { events.add(SimpleConditionEvent.violated(it, it.description)) }
                }
            }
        frozen("code must not set fields or call setters of non-DTO classes from another package", classes().should(condition))
    }

    @Test
    fun directoriesAreNotWide() = checkAllowed("wide-directory") { files ->
        files.groupBy { it.parent }.filterValues { it.size > WIDE_DIR_MAX }.keys.map { rel(it) }
    }

    @Test
    fun filesAreNotLong() = checkAllowed("long-file") { files ->
        files.filter { Files.readAllLines(it).size > LONG_FILE_MAX }.map { rel(it) }
    }

    @Test
    fun suppressHasReason() = checkAllowed("suppress-without-reason") { files ->
        files.flatMap { SourceScan.suppressWithoutReason(it, rel(it)) }
    }

    private fun rel(path: Path) = root.relativize(path).toString().replace('\\', '/')

    private fun frozen(description: String, rule: ArchRule) {
        FreezingArchRule.freeze(rule.`as`(description)).check(classes)
    }

    /** Runs a source scan over all Kotlin files and compares the findings with the check's allow file. */
    private fun checkAllowed(check: String, scan: (List<Path>) -> List<String>) {
        val found = withOccurrence(scan(kotlinFiles(root))).sorted()
        val allowFile = root.resolve("config/archunit/allow/$check.txt")
        if (update) {
            Files.createDirectories(allowFile.parent)
            Files.write(allowFile, found)
            return
        }
        val allowed = if (allowFile.exists()) Files.readAllLines(allowFile).filter { it.isNotBlank() }.toSet() else emptySet()
        val added = found.toSet() - allowed
        val stale = allowed - found.toSet()
        assertTrue(added.isEmpty()) { "[$check] new violations (fix them, never add to ${rel(allowFile)}):\n${added.joinToString("\n")}" }
        assertTrue(stale.isEmpty()) { "[$check] stale entries, delete them from ${rel(allowFile)}:\n${stale.joinToString("\n")}" }
    }

    private companion object {
        const val WIDE_DIR_MAX = 15
        const val LONG_FILE_MAX = 2000
    }
}

private fun kotlinFiles(module: Path): List<Path> = listOf("src/main/kotlin", "src/test/kotlin")
    .map { module.resolve(it) }
    .filter { it.exists() }
    .flatMap { dir -> Files.walk(dir).use { s -> s.filter { it.toString().endsWith(".kt") }.toList() } }
    .sorted()

/** Longest package prefix shared by all classes (the plugin's base package). */
private fun commonPackage(classes: JavaClasses): String = classes.map { it.packageName }.filter { it.isNotEmpty() }
    .map { it.split('.') }
    .reduceOrNull { a, b -> a.zip(b).takeWhile { (x, y) -> x == y }.map { it.first } }
    .orEmpty().joinToString(".")

/** The second and later occurrences of an equal key get `#n`, so counts stay stable without line numbers. */
private fun withOccurrence(keys: List<String>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return keys.map { key ->
        val n = (seen[key] ?: 0) + 1
        seen[key] = n
        if (n == 1) key else "$key#$n"
    }
}

private val SETTER = Regex("set[A-Z].*")

/** DTO = `@Serializable` or a Kotlin data class (has `copy` and `component1`); their state is meant to be public. */
private fun isDto(owner: JavaClass): Boolean = owner.isAnnotatedWith("kotlinx.serialization.Serializable") ||
    (owner.methods.any { it.name == "copy" } && owner.methods.any { it.name == "component1" })

private fun leaksState(access: JavaAccess<*>, classes: JavaClasses): Boolean {
    val owner = access.targetOwner
    val foreign = owner.packageName != access.originOwner.packageName && classes.contain(owner.name)
    return foreign && !isDto(owner) && !owner.isEnum && !owner.isInterface &&
        when (access) {
            is JavaFieldAccess -> access.accessType == JavaFieldAccess.AccessType.SET
            is JavaMethodCall ->
                access.name.matches(SETTER) && access.target.rawParameterTypes.size == 1 &&
                    access.target.rawReturnType.isEquivalentTo(Void.TYPE)
            else -> false
        }
}

private object SourceScan {
    private val suppress = Regex("""@(?:\w+:)?Suppress\(([^)]*)""")
    private val spaces = Regex("""\s+""")

    /** A line with string contents and comments blanked (indexes stay aligned), and whether it carried a comment. */
    private class Masked(val code: String, val hasComment: Boolean, val inBlock: Boolean)

    private fun mask(line: String, startInBlock: Boolean): Masked {
        val code = StringBuilder()
        var inBlock = startInBlock
        var hasComment = startInBlock
        var i = 0
        while (i < line.length) {
            val step =
                when {
                    inBlock -> {
                        inBlock = !line.startsWith("*/", i)
                        if (inBlock) 1 else 2
                    }
                    line.startsWith("//", i) -> {
                        hasComment = true
                        line.length - i
                    }
                    line.startsWith("/*", i) -> {
                        hasComment = true
                        inBlock = true
                        2
                    }
                    line[i] == '"' -> stringLength(line, i)
                    else -> 0
                }
            if (step == 0) {
                code.append(line[i++])
            } else {
                // Keep the quotes of a string so the annotation's argument list still has its shape.
                val keep = line[i] == '"'
                for (k in 0 until step) code.append(if (keep && (k == 0 || k == step - 1)) '"' else ' ')
                i += step
            }
        }
        return Masked(code.toString(), hasComment, inBlock)
    }

    /** Length of the string literal starting at [start], up to and including its closing quote. */
    private fun stringLength(line: String, start: Int): Int {
        var i = start + 1
        while (i < line.length && line[i] != '"') i += if (line[i] == '\\') 2 else 1
        return minOf(i + 1, line.length) - start
    }

    /** `@Suppress` needs a comment on the same or previous line saying why. */
    fun suppressWithoutReason(file: Path, rel: String): List<String> {
        var inBlock = false
        var previousIsComment = false
        val found = mutableListOf<String>()
        for (line in Files.readAllLines(file)) {
            val masked = mask(line, inBlock)
            inBlock = masked.inBlock
            val match = suppress.find(masked.code)
            if (match != null && !masked.hasComment && !previousIsComment) {
                found += "$rel:${line.substring(match.groups[1]!!.range).replace(spaces, " ").trim()}"
            }
            previousIsComment = masked.hasComment && masked.code.isBlank()
        }
        return found
    }
}
