package habrsearch.core

class QueryExpansionSuite extends munit.FunSuite:
  test("repairs both keyboard directions while preserving known input tokens") {
    val vocabulary = Set("утечки", "памяти", "java", "docker")
    val wrong = "entxrb gfvznb java вщслук"
    val variants = QueryExpansion.variants(wrong, SearchMode.Layout, Map.empty, vocabulary)
    assertEquals(variants, Vector(
      Expansion("layout", "entxrb", "утечки"),
      Expansion("layout", "gfvznb", "памяти"),
      Expansion("layout", "вщслук", "docker")
    ))
    assertEquals(QueryExpansion.variants(wrong, SearchMode.Baseline, Map.empty, vocabulary), Vector.empty)
  }

  test("selects only transliteration alternatives seen by the index") {
    val aliases = Map("джава" -> Vector("java", "jvm"), "java" -> Vector("джава"))
    val vocabulary = Set("джава", "java")
    assertEquals(QueryExpansion.variants("Джава JAVA", SearchMode.Translit, aliases, vocabulary),
      Vector(Expansion("translit", "джава", "java"), Expansion("translit", "java", "джава")))
  }
