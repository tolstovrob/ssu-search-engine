package habrsearch.inference

import habrsearch.core.Corpus
import io.circe.Encoder
import io.circe.syntax.*

import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.HexFormat
import scala.util.Using

private[inference] object PassageVectors:
  private val tokenLimit = 224
  private case class Span(passage_id: String, start_utf16: Int, end_utf16: Int) derives Encoder.AsObject
  private case class Chunk(article_id: String, chunk_id: String, text: String, spans: Vector[Span], vector: Vector[Float])
      derives Encoder.AsObject
  private case class Input(article: String, ordinal: Int, text: String, spans: Vector[Span], formatted: String)

  def build(model: Model, corpus: Path, output: Path): Unit =
    val target = output.toAbsolutePath
    val parent = Files.createDirectories(target.getParent)
    val temporary = Files.createTempFile(parent, ".vectors-", ".tmp")
    val checksum = Model.sha(corpus)
    val started = System.nanoTime()
    val cachePath = target.resolveSibling(target.getFileName.toString.stripSuffix(".jsonl") + ".cache.sqlite")
    var count = 0
    var reused = 0
    try
      Using.Manager { use =>
        val connection = use(DriverManager.getConnection(s"jdbc:sqlite:$cachePath"))
        Using.resource(connection.createStatement())(_.executeUpdate(
          "CREATE TABLE IF NOT EXISTS embeddings (key TEXT PRIMARY KEY, vector BLOB NOT NULL)"))
        connection.setAutoCommit(false)
        val lookup = use(connection.prepareStatement("SELECT vector FROM embeddings WHERE key = ?"))
        val store = use(connection.prepareStatement("INSERT OR REPLACE INTO embeddings VALUES (?, ?)"))
        val writer = use(Files.newBufferedWriter(temporary))
        writer.write(io.circe.Json.obj(
          "schema" -> 1.asJson, "fingerprint" -> model.fingerprint.asJson, "dimensions" -> Model.Dimension.asJson,
          "corpus_sha256" -> checksum.asJson, "chunk_tokens" -> tokenLimit.asJson
        ).noSpaces)
        writer.newLine()
        Corpus.read(corpus) { articles =>
          articles.flatMap(article => chunks(model, article)).grouped(8).foreach { batch =>
            val keys = batch.map(input => key(model.fingerprint, input.formatted))
            val cached = keys.map { id =>
              lookup.setString(1, id)
              Using.resource(lookup.executeQuery()) { rows =>
                if !rows.next() then None
                else
                  val bytes = rows.getBytes(1)
                  require(bytes.length == Model.Dimension * 4, "Неверный размер вектора в кеше")
                  val result = new Array[Float](Model.Dimension)
                  ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(result)
                  val norm = result.iterator.map(value => value.toDouble * value).sum
                  require(norm.isFinite && math.abs(norm - 1) < 0.001, "Повреждённый вектор в кеше")
                  reused += 1
                  Some(result)
              }
            }
            val missing = cached.indices.filter(i => cached(i).isEmpty)
            val calculated = if missing.isEmpty then Map.empty[Int, Array[Float]]
            else missing.zip(model.embeddings(missing.map(i => batch(i).formatted).toVector)).toMap
            calculated.foreach { (index, values) =>
              val buffer = ByteBuffer.allocate(Model.Dimension * 4).order(ByteOrder.LITTLE_ENDIAN)
              buffer.asFloatBuffer().put(values)
              store.setString(1, keys(index))
              store.setBytes(2, buffer.array())
              store.addBatch()
            }
            store.executeBatch()
            connection.commit()
            batch.indices.foreach { index =>
              val input = batch(index)
              val vector = cached(index).getOrElse(calculated(index))
              writer.write(Chunk(input.article, s"${input.article}-v-${input.ordinal}", input.text, input.spans,
                vector.toVector).asJson.noSpaces)
              writer.newLine()
              count += 1
            }
          }
        }
      }.get
      require(count > 0 && Model.sha(corpus) == checksum, "Пустой или изменившийся корпус")
      Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      println(f"Чанков: $count. Из кеша: $reused. Время: ${(System.nanoTime() - started) / 1e9}%.2f с.")
    finally Files.deleteIfExists(temporary)

  private def key(fingerprint: String, text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s"$fingerprint\u0000$text".getBytes(UTF_8)))

  private def chunks(model: Model, article: habrsearch.core.CorpusArticle): Vector[Input] =
    def tokens(value: String): Int = model.counter.encode(value).getIds.length
    val titleEnd = endWithin(article.title, 0, 48, tokens)
    val title = article.title.substring(0, titleEnd)
    val prefix = s"passage: $title\n\n"
    val budget = tokenLimit - tokens(prefix) - 4
    val output = Vector.newBuilder[Input]
    var pending = Vector.empty[(String, Span)]
    var ordinal = 0
    def joined(parts: Vector[(String, Span)]): String = parts.map(_._1).mkString("\n\n")
    def emit(): Unit =
      val text = if pending.isEmpty then title else joined(pending)
      output += Input(article.id, ordinal, text, pending.map(_._2), prefix + text)
      ordinal += 1
    for passage <- article.passages if passage.kind == "prose" && passage.text.nonEmpty do
      var start = 0
      while start < passage.text.length do
        val end = endWithin(passage.text, start, budget, tokens)
        val part = passage.text.substring(start, end) -> Span(passage.id, start, end)
        if pending.nonEmpty && tokens(prefix + joined(pending :+ part)) > tokenLimit then
          emit()
          val last = pending.last
          pending = Option.when(last._2.passage_id != passage.id && tokens(last._1) <= 96 &&
            tokens(prefix + joined(Vector(last, part))) <= tokenLimit)(last).toVector
        pending :+= part
        val overlap =
          if end < passage.text.length && passage.text.codePointCount(start, end) > 24 then
            passage.text.offsetByCodePoints(end, -24)
          else end
        start = overlap
    if pending.nonEmpty || ordinal == 0 then emit()
    output.result()

  private def endWithin(text: String, start: Int, limit: Int, tokens: String => Int): Int =
    val count = text.codePointCount(start, text.length)
    if count == 0 || tokens(text.substring(start)) <= limit then text.length
    else
      var low = 1
      var high = count
      while low < high do
        val middle = low + (high - low + 1) / 2
        val end = text.offsetByCodePoints(start, middle)
        if tokens(text.substring(start, end)) <= limit then low = middle else high = middle - 1
      text.offsetByCodePoints(start, low)
