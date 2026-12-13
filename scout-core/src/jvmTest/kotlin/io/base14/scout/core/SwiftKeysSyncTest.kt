package io.base14.scout.core

import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Swift apps can't see the Kotlin key constants, so ScoutKit keeps its own
 * copy. This fails when the two drift apart.
 */
class SwiftKeysSyncTest {
    private val swiftFile = File("../scout-ios/ScoutKit/Scout+Keys.swift")

    @Test
    fun swiftAttributesMatchKotlin() = assertMatches(ScoutAttributes::class.java, "Attributes")

    @Test
    fun swiftSpanNamesMatchKotlin() = assertMatches(ScoutSpans::class.java, "Spans")

    @Test
    fun swiftBeforeSendKeysMatchKotlin() = assertMatches(ScoutBeforeSend::class.java, "BeforeSend")

    private fun assertMatches(kotlin: Class<*>, swiftEnum: String) {
        assertTrue(swiftFile.exists(), "missing ${swiftFile.path}")
        val expected = kotlin.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .associate { camelCase(it.name) to it.get(null) as String }
        val swift = swiftConstants(swiftEnum)
        assertTrue(
            swift.isNotEmpty(),
            "couldn't parse Scout.$swiftEnum in ${swiftFile.path}: expected `    public enum $swiftEnum {` " +
                "holding `public static let name = \"value\"` lines, closed by `    }`",
        )
        assertEquals(expected.toSortedMap(), swift.toSortedMap(), "Scout.$swiftEnum")
    }

    /** `static let name = "value"` lines inside `public enum <name> { … }`. */
    private fun swiftConstants(enumName: String): Map<String, String> {
        val body = Regex("""public enum $enumName \{(.*?)\n    \}""", RegexOption.DOT_MATCHES_ALL)
            .find(swiftFile.readText())?.groupValues?.get(1) ?: return emptyMap()
        return Regex("""public static let (\w+) = "([^"]*)"""").findAll(body)
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun camelCase(constant: String): String =
        constant.lowercase().split('_').let { parts ->
            parts.first() + parts.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercase) }
        }
}
