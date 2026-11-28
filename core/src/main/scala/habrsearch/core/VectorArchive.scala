package habrsearch.core

import io.circe.{Decoder, Encoder}
import io.circe.parser.decode
import io.circe.syntax.*
import org.apache.lucene.document.{Document, Field, KnnFloatVectorField, LongPoint, StoredField, StringField}
import org.apache.lucene.index.VectorSimilarityFunction

import java.io.OutputStream
import java.nio.file.{Files, Path}
import java.security.{DigestInputStream, MessageDigest}
import java.time.Instant
import java.util.HexFormat
import scala.collection.BufferedIterator
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[core] final case class VectorManifest(
    schema: Int, fingerprint: String, dimensions: Int, corpus_sha256: String, chunk_tokens: Int
) derives Decoder, Encoder.AsObject

private[core] final case class ChunkSpan(passage_id: String, start_utf16: Int, end_utf16: Int)
    derives Decoder, Encoder.AsObject

private[core] final case class VectorChunk(
    article_id: String, chunk_id: String, text: String, spans: Vector[ChunkSpan], vector: Vector[Float]
) derives Decoder

private[core] final class VectorArchive private (manifest: VectorManifest, entries: BufferedIterator[VectorChunk]):
  import VectorArchive.*

  def documents(article: CorpusArticle): Vector[Document] =
    val chunks = Vector.newBuilder[Document]
    val byId = article.passages.map(passage => passage.id -> passage).toMap
    var ordinal = 0
    while entries.hasNext && entries.head.article_id == article.id do
      val chunk = entries.next()
      require(chunk.chunk_id == s"${article.id}-v-$ordinal", s"Неверный ID чанка: ${chunk.chunk_id}")
      require(chunk.text.nonEmpty, s"Пустой чанк: ${chunk.chunk_id}")
      val excerpts = chunk.spans.map { span =>
        val passage = byId.get(span.passage_id).filter(_.kind == "prose")
          .getOrElse(throw new IllegalArgumentException(s"Чанк ссылается на неверный абзац: ${chunk.chunk_id}"))
        require(span.start_utf16 >= 0 && span.end_utf16 > span.start_utf16 && span.end_utf16 <= passage.text.length,
          s"Чанк ссылается на неверный диапазон: ${chunk.chunk_id}")
        passage.text.substring(span.start_utf16, span.end_utf16)
      }
      if excerpts.nonEmpty then require(excerpts.mkString("\n\n") == chunk.text, s"Текст чанка изменился: ${chunk.chunk_id}")
      val doc = new Document()
      doc.add(new StringField("kind", "chunk", Field.Store.NO))
      doc.add(new StringField("article_id", article.id, Field.Store.YES))
      doc.add(new StringField("chunk_id", chunk.chunk_id, Field.Store.YES))
      doc.add(new StoredField("chunk_text", chunk.text))
      doc.add(new StoredField("chunk_spans", chunk.spans.asJson.noSpaces))
      article.hubs.distinct.foreach(hub => doc.add(new StringField("chunk_hubs", hub, Field.Store.NO)))
      article.rating.foreach(rating => doc.add(new LongPoint("chunk_rating", rating)))
      doc.add(new LongPoint("chunk_published_millis", Instant.parse(article.published_at).toEpochMilli))
      doc.add(new KnnFloatVectorField(FieldName, validate(chunk.vector, manifest.dimensions), VectorSimilarityFunction.COSINE))
      chunks += doc
      ordinal += 1
    require(ordinal > 0, s"В архиве отсутствуют чанки для статьи ${article.id}")
    chunks.result()

  def finish(path: Path): Unit =
    require(!entries.hasNext, "В архиве остались чанки без статьи")
    Files.writeString(path.resolve(ManifestFile), manifest.asJson.spaces2 + "\n")

private[core] object VectorArchive:
  val Dimension = 384
  val FieldName = "embedding"
  val ManifestFile = "vector-model.json"

  def use[A](file: Option[Path], corpus: Path)(operation: Option[VectorArchive] => A): A =
    file.fold(operation(None)) { path =>
      Using.resource(Files.lines(path)) { lines =>
        val input = lines.iterator().asScala.zipWithIndex
        require(input.hasNext, "Пустой архив векторов")
        val header = decodeLine[VectorManifest](path, input.next())
        require(header.schema == 1 && header.dimensions == Dimension && header.fingerprint.nonEmpty,
          "Неизвестные параметры архива векторов")
        require(header.corpus_sha256 == digest(corpus), "Архив векторов рассчитан для другого корпуса")
        val entries = input.map(decodeLine[VectorChunk](path, _)).buffered
        operation(Some(new VectorArchive(header, entries)))
      }
    }

  def validate(values: Vector[Float], dimensions: Int): Array[Float] =
    require(values.size == dimensions && values.forall(value => java.lang.Float.isFinite(value)),
      s"Ожидается $dimensions конечных чисел")
    val norm = math.sqrt(values.iterator.map(x => x.toDouble * x).sum)
    require(math.abs(norm - 1.0) < 0.001, "Вектор должен иметь единичную длину")
    values.toArray

  def manifest(path: Path): Option[VectorManifest] =
    val file = path.resolve(ManifestFile)
    Option.when(Files.isRegularFile(file))(decodeLine[VectorManifest](file, Files.readString(file) -> 0))

  private def decodeLine[A: Decoder](file: Path, row: (String, Int)): A =
    val (line, index) = row
    decode[A](line).fold(error => throw new IllegalArgumentException(s"$file:${index + 1}: ${error.getMessage}", error), identity)

  private def digest(path: Path): String =
    val sha = MessageDigest.getInstance("SHA-256")
    Using.resource(new DigestInputStream(Files.newInputStream(path), sha))(_.transferTo(OutputStream.nullOutputStream()))
    HexFormat.of().formatHex(sha.digest())
