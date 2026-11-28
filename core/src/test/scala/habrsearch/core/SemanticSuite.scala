package habrsearch.core

class SemanticSuite extends munit.FunSuite:
  private def hit(id: String, score: Float): SearchHit =
    SearchHit(id, id, "", "", "", Vector.empty, Vector.empty, None, None, score)

  test("reciprocal rank fusion combines ranks and retains supporting vector evidence") {
    val lexical = Vector(hit("first", 100f), hit("both", 15f))
    val semantic = Vector(hit("both", 0.9f).copy(passage_id = Some("both-4")), hit("vector-only", 0.8f))
    val fused = SemanticSearch.fuse(lexical, semantic, 3)
    assertEquals(fused.map(_.id), Vector("both", "first", "vector-only"))
    assertEquals(fused.head.passage_id, Some("both-4"))
    assertEquals(fused.head.ranking, Some(Ranking(Some(2), Some(1), Some(0.9f))))
    assertEqualsDouble(fused.head.score.toDouble, 1.0 / 62 + 1.0 / 61, 1e-8)
    assertEquals(SemanticSearch.fuse(lexical, semantic, 3, (1, 2)).map(_.id), Vector("both", "vector-only", "first"))
  }
