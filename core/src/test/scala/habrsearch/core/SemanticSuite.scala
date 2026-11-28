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

  test("reranks the scored prefix with stable ties and keeps candidates outside it") {
    val initial = Vector(hit("a", 1f), hit("b", 0.9f), hit("c", 0.8f), hit("tail", 0.7f))
    val reranked = SemanticSearch.applyScores(initial, Vector(-2f, 2f, 2f))
    assertEquals(reranked.map(_.id), Vector("b", "c", "a", "tail"))
    assertEquals(reranked.last, initial.last)
  }

  test("MMR promotes a near-scoring candidate with different tags") {
    val hits = Vector(hit("a", 1f).copy(tags = Vector("Scala")), hit("b", 0.98f).copy(tags = Vector("scala")),
      hit("c", 0.91f).copy(tags = Vector("Docker")), hit("d", 0.55f))
    assertEquals(SemanticSearch.diversify(hits, 3).map(_.id), Vector("a", "c", "b"))
  }
