package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContactMatcherTest {

    @Test
    fun englishWithSpace_matchesCompact() {
        assertEquals(0, ContactMatcher.rank("johnsmith", "John Smith"))
        assertEquals("John Smith", ContactMatcher.bestMatch(listOf("John Smith", "Alice"), "john smith"))
    }

    @Test
    fun underscoreRemovedBothSides() {
        assertTrue(ContactMatcher.matches("alice01", "Alice_01"))
        assertTrue(ContactMatcher.matches("Alice_01", "alice01"))
    }

    @Test
    fun chineseExact_matches() {
        assertEquals(0, ContactMatcher.rank("张三", "张三"))
        assertEquals("张三", ContactMatcher.bestMatch(listOf("李四", "张三"), "张三"))
    }

    @Test
    fun ranking_exactBeatsContains() {
        assertEquals("Bob", ContactMatcher.bestMatch(listOf("Bobby", "Bob"), "Bob"))
        assertEquals(1, ContactMatcher.rank("Bobby", "Bob"))
        assertEquals(2, ContactMatcher.rank("Mr Bob Lee", "Bob"))
    }

    @Test
    fun nonMatch_returnsNull() {
        assertNull(ContactMatcher.bestMatch(listOf("Alice", "张三"), "Bob"))
        assertNull(ContactMatcher.rank("Alice", "Bob"))
    }

    @Test
    fun fullWidth_normalized() {
        assertTrue(ContactMatcher.matches("Ｊｏｈｎ１２３", "John123"))
    }
}
