package habrsearch.core

import org.apache.lucene.store.ByteBuffersDirectory

import scala.util.Using

class SuggestionsSuite extends munit.FunSuite:
  test("reloads a persisted prefix index and ranks matching suggestions by weight") {
    Using.resource(new ByteBuffersDirectory()) { directory =>
      Using.resource(new Suggestions(directory)) { builder =>
        builder.save(Iterator("Поиск по статьям" -> 20L, "Поисковый движок" -> 60L, "Lucene" -> 55L))
      }
      Using.resource(new Suggestions(directory)) { search =>
        assert(search.load())
        assertEquals(search.complete("ПОИС", 2), Vector("Поисковый движок", "Поиск по статьям"))
        assertEquals(search.complete("lu", 2), Vector("Lucene"))
        assertEquals(search.complete("x", 2), Vector.empty)
      }
    }
  }
