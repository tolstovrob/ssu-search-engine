package habrsearch.core

import org.apache.lucene.document.{Document, Field, TextField}
import org.apache.lucene.index.{DirectoryReader, IndexWriter, IndexWriterConfig}
import org.apache.lucene.store.ByteBuffersDirectory

import scala.util.Using

class SpellingSuite extends munit.FunSuite:
  test("suggests a surface form while preserving identifiers and known terms") {
    Using.Manager { use =>
      val directory = use(new ByteBuffersDirectory())
      val analyzer = use(CodeSearch.analyzer(indexing = true))
      Using.resource(new IndexWriter(directory, new IndexWriterConfig(analyzer))) { writer =>
        val doc = new Document()
        doc.add(new TextField("spell_text", "утечка памяти camelcase dotted camel", Field.Store.NO))
        writer.addDocument(doc)
      }
      val spelling = new Spelling(use(DirectoryReader.open(directory)))
      assertEquals(spelling.variants("утчека. памяти camelCsae camel_csae foo.doted", Set("памяти")),
        Vector(Expansion("spelling", "утчека", "утечка")))
    }.get
  }
