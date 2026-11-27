package habrsearch.scraper

import java.net.URI
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

object Main:
  def main(args: Array[String]): Unit =
    try
      args.toList match
        case "enqueue" :: path :: seeds :: Nil =>
          val urls = Files.readAllLines(Path.of(seeds)).asScala.map(_.trim)
            .filter(line => line.nonEmpty && !line.startsWith("#")).map(URI.create)
          require(urls.forall(HabrUrl.articleId(_).nonEmpty), "В списке есть URL вне русскоязычных статей Хабра")
          Snapshot.open(Path.of(path))(_.enqueue(urls.toVector))
        case "discover" :: path :: first :: last :: pages if pages.nonEmpty =>
          val years = first.toInt to last.toInt
          require(years.nonEmpty, "Первый год должен предшествовать последнему или совпадать с ним")
          val urls = pages.toVector.map(URI.create)
          require(urls.forall(HabrUrl.isHub), "Ожидаются URL страниц хабов")
          Fetcher.use(contact()) { fetcher =>
            Snapshot.open(Path.of(path))(_.discover(fetcher, urls, years))
          }
        case "fetch" :: path :: limit :: Nil =>
          val count = limit.toIntOption.filter(_ > 0).getOrElse(throw new IllegalArgumentException("Нужен положительный лимит"))
          Fetcher.use(contact()) { fetcher =>
            Snapshot.open(Path.of(path))(_.fetch(fetcher, count))
          }
        case "parse" :: path :: Nil =>
          Snapshot.open(Path.of(path))(_.writeJsonl())
        case _ =>
          throw new IllegalArgumentException(
            "Команды: enqueue <снимок> <файл URL>, discover <снимок> <год с> <год по> <хаб...>, fetch <снимок> <лимит>, parse <снимок>"
          )
    catch
      case NonFatal(error) =>
        System.err.println(error.getMessage)
        sys.exit(1)

  private def contact(): String =
    sys.env.get("HABR_CRAWLER_CONTACT").filter(_.matches("[^\\s@]+@[^\\s@]+"))
      .getOrElse(throw new IllegalArgumentException("Укажите контактный e-mail в HABR_CRAWLER_CONTACT"))
