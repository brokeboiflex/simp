package com.anytech.simp.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SimpContactLookupTest {
    @Test
    fun normalizeDigitsStripsNonNumeric() {
        assertEquals("15550101234", SimpContactLookup.normalizeDigits("+1 555-010 1234"))
        assertEquals("", SimpContactLookup.normalizeDigits("abc"))
    }

    @Test
    fun t9DigitsHandlesAsciiAndPolishDiacritics() {
        assertEquals("25423", SimpContactLookup.toT9Digits("Alice"))
        assertEquals("9652", SimpContactLookup.toT9Digits("Żółć"))
        assertEquals("526123", SimpContactLookup.toT9Digits("Jan 123"))
    }

    @Test
    fun avatarInitialFallsBackToFirstDigitOrHash() {
        assertEquals("A", SimpUiTokens.avatarInitial("Alice Nowak", "+15550101234"))
        assertEquals("T", SimpUiTokens.avatarInitial(null, "T-Mobile"))
        assertEquals("1", SimpUiTokens.avatarInitial(null, "+15550101234"))
        assertEquals("#", SimpUiTokens.avatarInitial("", ""))
    }
}
