package habrsearch.core

import org.apache.lucene.analysis.ru.RussianAnalyzer
import org.apache.lucene.document.{Document, Field, TextField}
import org.apache.lucene.index.{DirectoryReader, IndexWriter, IndexWriterConfig}
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.store.ByteBuffersDirectory
import org.apache.lucene.util.QueryBuilder

import scala.util.Using

class SynonymsSuite extends munit.FunSuite:
  test("expands multiword synonyms at query time and keeps the variant contiguous") {
    Using.Manager { use =>
      val directory = use(new ByteBuffersDirectory())
      val base = use(new RussianAnalyzer())
      Using.resource(new IndexWriter(directory, new IndexWriterConfig(base))) { writer =>
        for body <- Vector("Утечка памяти", "Утечка без остановки после потери памяти") do
          val doc = new Document()
          doc.add(new TextField("body", body, Field.Store.NO))
          writer.addDocument(doc)
      }
      val search = new IndexSearcher(use(DirectoryReader.open(directory)))
      val query = new QueryBuilder(use(Synonyms.analyzer()))
      query.setAutoGenerateMultiTermSynonymsPhraseQuery(true)
      assertEquals(search.count(new QueryBuilder(base).createBooleanQuery("body", "memory leak")), 0)
      assertEquals(search.count(query.createBooleanQuery("body", "memory leak")), 1)
    }.get
  }
