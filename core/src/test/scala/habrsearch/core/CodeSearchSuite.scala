package habrsearch.core

import org.apache.lucene.document.Document
import org.apache.lucene.index.{DirectoryReader, IndexWriter, IndexWriterConfig}
import org.apache.lucene.search.{BooleanQuery, IndexSearcher}
import org.apache.lucene.store.ByteBuffersDirectory
import org.apache.lucene.util.QueryBuilder

import scala.util.Using

class CodeSearchSuite extends munit.FunSuite:
  test("literal code phrases are case-sensitive and do not cross block boundaries") {
    withCode(Vector("lines one", "two lines", "auto result = C++", "val CamelCase = 1")) { (searcher, builder) =>
      assertEquals(searcher.count(CodeSearch.literal(builder, "one two")), 0)
      assertEquals(searcher.count(CodeSearch.literal(builder, "val CamelCase")), 1)
      assertEquals(searcher.count(CodeSearch.literal(builder, "val camelcase")), 0)
      assertEquals(searcher.count(CodeSearch.literal(builder, "C++")), 1)
    }
  }

  test("code search keeps exact symbols and searches their camelCase and snake_case parts") {
    withCode(Vector("val camelCase = snake_case", "java.lang.OutOfMemoryError: Java heap space")) { (searcher, builder) =>
      for term <- Vector("camel", "snake", "java.lang.OutOfMemoryError") do
        val query = new BooleanQuery.Builder()
        CodeSearch.addUnquoted(query, builder, term)
        assertEquals(searcher.count(query.build()), 1, term)
      val stack = "Exception in thread \"main\" java.lang.OutOfMemoryError\n at example.Main.run(Main.java:1)"
      assertEquals(CodeSearch.quotedPhrases(stack), Vector.empty)
      assertEquals(CodeSearch.unquoted(stack), stack)
      assertEquals(CodeSearch.quotedPhrases("ошибка \"Java heap space\""), Vector("Java heap space"))
    }
  }

  private def withCode(blocks: Vector[String])(test: (IndexSearcher, QueryBuilder) => Unit): Unit =
    Using.Manager { use =>
      val directory = use(new ByteBuffersDirectory())
      val index = use(CodeSearch.analyzer(indexing = true))
      val query = use(CodeSearch.analyzer())
      Using.resource(new IndexWriter(directory, new IndexWriterConfig(index))) { writer =>
        val doc = new Document()
        CodeSearch.add(doc, blocks)
        writer.addDocument(doc)
      }
      val reader = use(DirectoryReader.open(directory))
      test(new IndexSearcher(reader), new QueryBuilder(query))
    }.get
