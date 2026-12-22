package io.jnkscli.core.text

import io.jnkscli.core.model.Spec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Spec("NAMING-01", "NAMING-02", "NAMING-03", "CONFIG-06", "TRIGGER-06", "IO-02", "IO-03", "API-01")
class CoreTextTest {
    @Test
    @Spec("NAMING-01", "IO-02", "IO-03", "API-01")
    fun `AsciiTables classifies hex nibbles, identifiers, digits, printable ASCII, controls, and Windows prefixes`() {
        assertEquals(0, AsciiTables.hexNibble('0'))
        assertEquals(9, AsciiTables.hexNibble('9'))
        assertEquals(10, AsciiTables.hexNibble('a'))
        assertEquals(15, AsciiTables.hexNibble('f'))
        assertEquals(10, AsciiTables.hexNibble('A'))
        assertEquals(15, AsciiTables.hexNibble('F'))
        assertEquals(-1, AsciiTables.hexNibble('g'))
        assertEquals(-1, AsciiTables.hexNibble('/'))
        assertEquals(-1, AsciiTables.hexNibble('\u00FF'))

        assertTrue(AsciiTables.isIdentifier("service-a_1.0"))
        assertFalse(AsciiTables.isIdentifier(""))
        assertFalse(AsciiTables.isIdentifier("a/b"))
        assertFalse(AsciiTables.isIdentifier("café"))

        assertTrue(AsciiTables.isAsciiDigits("0123456789"))
        assertFalse(AsciiTables.isAsciiDigits(""))
        assertFalse(AsciiTables.isAsciiDigits("+12"))
        assertFalse(AsciiTables.isAsciiDigits("12a"))

        assertTrue(AsciiTables.isPrintableAscii("service-a:feature/login#42 ~!@#"))
        assertFalse(AsciiTables.isPrintableAscii("a\tb"))
        assertFalse(AsciiTables.isPrintableAscii("a\u001Bb"))
        assertFalse(AsciiTables.isPrintableAscii("a\u007Fb"))
        assertFalse(AsciiTables.isPrintableAscii("café"))

        assertTrue(AsciiTables.hasControlChars("a\u0000b"))
        assertFalse(AsciiTables.hasControlChars("a\u007Fb", includeDel = false))
        assertTrue(AsciiTables.hasControlChars("a\u007Fb", includeDel = true))

        assertTrue(AsciiTables.isWindowsDrivePrefix("C:\\foo"))
        assertTrue(AsciiTables.isWindowsDrivePrefix("z:bar"))
        assertFalse(AsciiTables.isWindowsDrivePrefix("1:bar"))
        assertFalse(AsciiTables.isWindowsDrivePrefix("C"))
    }

    @Test
    @Spec("NAMING-02", "API-01")
    fun `PercentCodec decodes preserving plus, fast-paths clean inputs, and encodes Jenkins branch & URL segments`() {
        val clean = "main-branch_1.0"
        assertSame(clean, PercentCodec.decodePreservingPlus(clean))
        assertSame(clean, PercentCodec.encodePathSegment(clean))
        assertSame(clean, PercentCodec.encodeJenkinsBranchName(clean))

        // Literal '+' must survive decoding intact (rel/1.0+b)
        assertEquals("rel/1.0+b", PercentCodec.decodePreservingPlus("rel%2F1.0+b"))
        assertEquals("feature/café+1", PercentCodec.decodePreservingPlus("feature%2Fcaf%C3%A9+1"))
        // Double-decode matches multibranch URL encoding
        val encoded = PercentCodec.encodePathSegment(PercentCodec.encodeJenkinsBranchName("fix#12/a+b café"))
        assertEquals("fix%252312%252Fa%2Bb%20caf%C3%A9", encoded)
        val once = PercentCodec.decodePreservingPlus(encoded)
        assertEquals("fix%2312%2Fa+b café", once)
        assertEquals("fix#12/a+b café", PercentCodec.decodePreservingPlus(once))

        // Malformed escapes degrade safely to raw input
        assertEquals("bad%ZZval", PercentCodec.decodePreservingPlus("bad%ZZval"))
        assertEquals("trail%", PercentCodec.decodePreservingPlus("trail%"))
        assertEquals("short%2", PercentCodec.decodePreservingPlus("short%2"))

        // Jenkins NameEncoder dot & special rules
        assertEquals("", PercentCodec.encodeJenkinsBranchName(""))
        assertEquals("%2E", PercentCodec.encodeJenkinsBranchName("."))
        assertEquals("%2E%2E", PercentCodec.encodeJenkinsBranchName(".."))
        assertEquals("a=b,c+d@e(1)", PercentCodec.encodeJenkinsBranchName("a=b,c+d@e(1)"))
    }

    @Test
    @Spec("CONFIG-06", "TRIGGER-06", "IO-02")
    fun `GlobMatcher matches wildcards accurately and resists ReDoS backtracking`() {
        assertTrue(GlobMatcher.matches("release/*", "release/1.2"))
        assertTrue(GlobMatcher.matches("release/*", "RELEASE/1.2", ignoreCase = true))
        assertFalse(GlobMatcher.matches("release/*", "RELEASE/1.2", ignoreCase = false))
        assertTrue(GlobMatcher.matches("*.txt", "logs/out.txt"))
        assertTrue(GlobMatcher.matches("v?.?", "v1.2"))
        assertFalse(GlobMatcher.matches("v?.?", "v10.2"))
        assertTrue(GlobMatcher.matches("***", ""))
        assertTrue(GlobMatcher.matches("a*b*c", "axxxbyyyc"))
        assertFalse(GlobMatcher.matches("a*b*c", "axxxbyyy"))
        // Values containing literal '*' aligned with pattern '*' must still backtrack cleanly
        assertTrue(GlobMatcher.matches("*a", "*xa"))
        assertTrue(GlobMatcher.matches("a*b", "a*xb"))
        assertTrue(GlobMatcher.matches("**a", "**xa"))
        assertTrue(GlobMatcher.matches("*/main", "*/sub/main"))

        // Adversarial ReDoS input that would stall naive regex backtracking finishes instantly
        val evilPattern = "*a".repeat(30) + "b"
        val evilInput = "a".repeat(60)
        assertFalse(GlobMatcher.matches(evilPattern, evilInput))
    }

    @Test
    @Spec("NAMING-02", "API-01", "TRIGGER-05")
    fun `PathNormalizer normalizes slashes and anchors context path prefixes strictly`() {
        assertEquals("Platform/CI-Service-A", PathNormalizer.normalizeSlashes(" /Platform// CI-Service-A / "))
        assertEquals("", PathNormalizer.normalizeSlashes("///"))

        assertEquals("/queue/item/20/", PathNormalizer.stripContextPathPrefix("/ci/queue/item/20/", "/ci"))
        assertNull(PathNormalizer.stripContextPathPrefix("/queue/item/20/", "/ci"))
        assertNull(PathNormalizer.stripContextPathPrefix("/cix/queue/item/20/", "/ci"))
        assertNull(PathNormalizer.stripContextPathPrefix("/ci", "/ci", allowExactMatch = false))
        assertEquals("/", PathNormalizer.stripContextPathPrefix("/ci", "/ci", allowExactMatch = true))
        assertEquals("/queue/item/20/", PathNormalizer.stripContextPathPrefix("/queue/item/20/", ""))
    }
}
