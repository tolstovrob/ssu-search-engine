package habrsearch.scraper

import io.circe.Json
import io.circe.syntax.*
import org.jsoup.Jsoup

import java.io.{BufferedOutputStream, OutputStream}
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.{DigestOutputStream, MessageDigest}
import java.sql.{Connection, DriverManager}
import java.util.HexFormat
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using

final class Snapshot(root: Path, db: Connection):
  private val raw = Files.createDirectories(root.resolve("raw"))

  Using.resource(db.createStatement())(_.executeUpdate(
    """CREATE TABLE IF NOT EXISTS queue (
      |  id TEXT PRIMARY KEY, url TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'pending',
      |  sha256 TEXT, message TEXT
      |)""".stripMargin
  ))

  def enqueue(urls: Iterable[URI]): Unit =
    Using.resource(db.prepareStatement("INSERT OR IGNORE INTO queue(id, url) VALUES (?, ?)")) { insert =>
      for uri <- urls do
        val id = HabrUrl.articleId(uri).getOrElse(throw new IllegalArgumentException(s"URL статьи: $uri"))
        insert.setString(1, id)
        insert.setString(2, HabrUrl.clean(uri).toString)
        insert.executeUpdate()
    }

  def discover(fetcher: => Fetcher, pages: Vector[URI], years: Range.Inclusive): Unit =
    lazy val network = fetcher
    val lists = pages.distinct.map { page =>
      val name = page.getPath.stripSuffix("/").stripPrefix("/ru/hubs/").replace('/', '-')
      val archive = root.resolve("discovery").resolve(s"$name.html")
      if !Files.exists(archive) then atomicWrite(archive, network.html(page, HabrUrl.isHub))
      val doc = Jsoup.parse(Files.readString(archive), page.toString)
      val candidates = doc.select("article").asScala.toVector.flatMap { card =>
        val year = Option(card.selectFirst("time[datetime]"))
          .flatMap(_.attr("datetime").take(4).toIntOption)
        Option.when(year.exists(years.contains))(card).toVector
          .flatMap(_.select("a[href]").asScala)
          .flatMap(link => scala.util.Try(URI.create(link.absUrl("href"))).toOption)
          .find(HabrUrl.articleId(_).nonEmpty)
      }
      println(s"$page: ${candidates.size} кандидатов за ${years.start}–${years.end}")
      candidates
    }
    val size = lists.map(_.size).maxOption.getOrElse(0)
    enqueue((0 until size).flatMap(i => lists.flatMap(_.lift(i))))

  def fetch(fetcher: => Fetcher, limit: Int): Unit =
    // Earlier checkpoints stopped on 451. Mark these URLs unavailable without requesting them again.
    Using.resource(db.createStatement())(_.executeUpdate(
      "UPDATE queue SET status = 'skipped' WHERE status = 'pending' AND message LIKE 'HTTP 451:%'"
    ))
    val pending = rows("pending").take(limit)
    lazy val network = fetcher
    for (id, uri, _) <- pending do
      val file = raw.resolve(s"$id.html")
      try
        if !Files.exists(file) then atomicWrite(file, network.html(uri, HabrUrl.articleId(_).contains(id)))
        update(id, "saved", Some(ArticleParser.hash(Files.readAllBytes(file))), None)
        println(s"Сохранено $id")
      catch
        case skipped: PageSkipped =>
          update(id, "skipped", None, Some(skipped.getMessage))
          System.err.println(skipped.getMessage)
        case stopped: CrawlStopped =>
          update(id, "pending", None, Some(stopped.getMessage))
          throw stopped

  def writeJsonl(): Unit =
    val seen = mutable.HashSet.empty[String]
    val rejected = Vector.newBuilder[Json]
    val coverage = Vector[(String, Article => Boolean)](
      "author" -> (_.author.nonEmpty), "hubs" -> (_.hubs.nonEmpty), "tags" -> (_.tags.nonEmpty),
      "code_blocks" -> (_.code_blocks.nonEmpty), "rating" -> (_.rating.nonEmpty),
      "views" -> (_.views.nonEmpty), "bookmarks" -> (_.bookmarks.nonEmpty),
      "comments_count" -> (_.comments_count.nonEmpty)
    )
    val presentFields = mutable.Map.from(coverage.map((name, _) => name -> 0))
    val years = mutable.Map.empty[String, Int]
    val hubs = mutable.Map.empty[String, Int]
    val digest = MessageDigest.getInstance("SHA-256")
    var rawBytes = 0L

    atomicOutput(root.resolve("articles.jsonl")) { output =>
      val jsonl = new DigestOutputStream(output, digest)
      for (id, uri, expectedHash) <- rows("saved").sortBy(_._1) do
        val file = raw.resolve(s"$id.html")
        val bytes = Files.readAllBytes(file)
        rawBytes += bytes.length
        require(expectedHash.contains(ArticleParser.hash(bytes)), s"Контрольная сумма $file изменилась")
        val parsed = ArticleParser.parse(new String(bytes, UTF_8), uri, Files.getLastModifiedTime(file).toInstant,
          s"raw/$id.html")
        parsed match
          case Right(article) if seen.add(article.content_hash) =>
            jsonl.write((article.asJson.noSpaces + "\n").getBytes(UTF_8))
            val year = article.published_at.take(4)
            years(year) = years.getOrElse(year, 0) + 1
            article.hubs.foreach(hub => hubs(hub) = hubs.getOrElse(hub, 0) + 1)
            coverage.foreach { (name, present) =>
              if present(article) then presentFields(name) += 1
            }
          case Right(_) => rejected += rejection(id, "дубликат текста")
          case Left(reason) => rejected += rejection(id, reason)
    }

    val exclusions = rejected.result()
    val manifest = Json.obj(
      "articles" -> seen.size.asJson,
      "rejected" -> exclusions.size.asJson,
      "skipped_http" -> rows("skipped").size.asJson,
      "pending" -> rows("pending").size.asJson,
      "jsonl_sha256" -> HexFormat.of().formatHex(digest.digest()).asJson,
      "schema_version" -> "1".asJson,
      "parser_version" -> "2".asJson,
      "raw_bytes" -> rawBytes.asJson,
      "years" -> scala.collection.immutable.TreeMap.from(years).asJson,
      "hubs" -> scala.collection.immutable.TreeMap.from(hubs).asJson,
      "present_fields" -> scala.collection.immutable.TreeMap.from(presentFields).asJson
    )
    atomicWrite(root.resolve("rejected.jsonl"), exclusions.map(_.noSpaces + "\n").mkString.getBytes(UTF_8))
    atomicWrite(root.resolve("manifest.json"), (manifest.spaces2 + "\n").getBytes(UTF_8))
    println(s"JSONL: ${seen.size} статей, ${exclusions.size} исключено")

  private def rejection(id: String, reason: String): Json =
    Json.obj("id" -> id.asJson, "reason" -> reason.asJson)

  private def rows(status: String): Vector[(String, URI, Option[String])] =
    Using.resource(db.prepareStatement("SELECT id, url, sha256 FROM queue WHERE status = ? ORDER BY rowid")) { query =>
      query.setString(1, status)
      Using.resource(query.executeQuery()) { result =>
        val records = Vector.newBuilder[(String, URI, Option[String])]
        while result.next() do
          records += ((result.getString(1), URI.create(result.getString(2)), Option(result.getString(3))))
        records.result()
      }
    }

  private def update(id: String, status: String, hash: Option[String], message: Option[String]): Unit =
    Using.resource(db.prepareStatement("UPDATE queue SET status = ?, sha256 = ?, message = ? WHERE id = ?")) { statement =>
      statement.setString(1, status)
      statement.setString(2, hash.orNull)
      statement.setString(3, message.orNull)
      statement.setString(4, id)
      statement.executeUpdate()
    }

  private def atomicWrite(file: Path, bytes: Array[Byte]): Unit =
    atomicOutput(file)(_.write(bytes))

  private def atomicOutput(file: Path)(write: OutputStream => Unit): Unit =
    Files.createDirectories(file.getParent)
    val temporary = Files.createTempFile(file.getParent, file.getFileName.toString, ".tmp")
    try
      Using.resource(new BufferedOutputStream(Files.newOutputStream(temporary)))(write)
      Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(temporary)

object Snapshot:
  def open[A](root: Path)(use: Snapshot => A): A =
    Files.createDirectories(root)
    Using.resource(java.nio.channels.FileChannel.open(root.resolve(".lock"),
      java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) { channel =>
      val lock = Option(channel.tryLock()).getOrElse(throw new IllegalStateException("Снимок уже открыт"))
      Using.resource(lock) { _ =>
        Using.resource(DriverManager.getConnection(s"jdbc:sqlite:${root.resolve("queue.sqlite")}")) { db =>
          use(new Snapshot(root, db))
        }
      }
    }
