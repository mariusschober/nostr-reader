package com.reader.app

import com.reader.app.core.SearchQuery
import org.junit.Assert.*
import org.junit.Test

class SearchQueryTest {
  @Test fun asTypedComesFirstAndTheOtherSpellingsFollow() {
    assertEquals(listOf("hello", "hellö"), SearchQuery.umlautVariants("hello"))
    assertEquals(listOf("muller", "müller"), SearchQuery.umlautVariants("muller"))
    assertEquals("müller", SearchQuery.umlautVariants("mueller")[1])
    assertTrue("straße" in SearchQuery.umlautVariants("strasse"))
    assertTrue("Über" in SearchQuery.umlautVariants("über"))
    assertTrue("über" in SearchQuery.umlautVariants("Über"))
    assertTrue(SearchQuery.umlautVariants("   ").isEmpty())
    assertTrue(SearchQuery.umlautVariants("uebermassen").size <= 6)
  }
}
