package habrsearch.cli

import habrsearch.core.{IndexBuilder, SearchIndex}

import java.nio.file.Path
import scala.util.Using
import scala.util.control.NonFatal

object Main:
  def main(args: Array[String]): Unit =
    try
      args.toList match
        case "index" :: source :: output :: Nil =>
          val count = IndexBuilder.build(Path.of(source), Path.of(output))
          println(s"Проиндексировано статей: $count")
        case "search" :: directory :: words if words.nonEmpty =>
          Using.resource(SearchIndex.open(Path.of(directory))) { index =>
            val response = index.search(words.mkString(" "), withFacets = true)
            if response.hits.isEmpty then println("Совпадений нет")
            response.hits.zipWithIndex.foreach { (hit, offset) =>
              val snippet = org.jsoup.parser.Parser.unescapeEntities(
                hit.snippet.replace("<mark>", "").replace("</mark>", ""), false)
              println(f"${offset + 1}%2d. ${hit.title} (${hit.score}%.3f)")
              println(s"    ${hit.url}\n    $snippet")
            }
          }
        case "explain" :: directory :: id :: words if words.nonEmpty =>
          Using.resource(SearchIndex.open(Path.of(directory))) { index =>
            println(index.explain(words.mkString(" "), id).getOrElse("Статья не найдена"))
          }
        case _ =>
          throw new IllegalArgumentException("Команды: index <JSONL> <новый каталог>, search <индекс> <запрос>, explain <индекс> <ID> <запрос>")
    catch
      case NonFatal(error) =>
        System.err.println(error.getMessage)
        sys.exit(1)
