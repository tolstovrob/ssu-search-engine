package habrsearch.cli

import habrsearch.core.{IndexBuilder, SearchIndex, SearchMode}

import java.nio.file.Path
import scala.util.Using
import scala.util.control.NonFatal

object Main:
  def main(args: Array[String]): Unit =
    try
      args.toList match
        case "index" :: source :: output :: options =>
          val flags = options.grouped(2).map {
            case List(key @ ("--lemmas" | "--vectors"), path) => key -> Path.of(path)
            case _ => throw new IllegalArgumentException("Ожидаются --lemmas <словарь> и/или --vectors <архив>")
          }.toMap
          require(flags.size * 2 == options.size, "Каждый параметр можно указать только один раз")
          val count = IndexBuilder.build(Path.of(source), Path.of(output), flags.get("--lemmas"), flags.get("--vectors"))
          println(s"Проиндексировано статей: $count")
        case "search" :: directory :: words if words.nonEmpty =>
          Using.resource(SearchIndex.open(Path.of(directory))) { index =>
            val (mode, query) = queryArgs(words)
            val response = index.search(query, withFacets = true, mode = mode)
            response.fallback.foreach(note => System.err.println(note))
            if response.expansions.nonEmpty then
              println(response.expansions.map(e => s"${e.from} → ${e.to}").mkString("Варианты: ", ", ", ""))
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
            val (mode, query) = queryArgs(words)
            println(index.explain(query, id, mode = mode).getOrElse("Статья не найдена"))
          }
        case _ =>
          throw new IllegalArgumentException("Команды: index <JSONL> <новый каталог>, search <индекс> <запрос>, explain <индекс> <ID> <запрос>")
    catch
      case NonFatal(error) =>
        System.err.println(error.getMessage)
        sys.exit(1)

  private def queryArgs(words: List[String]): (SearchMode, String) = words match
    case "--mode" :: value :: query if query.nonEmpty => (SearchMode.parse(value), query.mkString(" "))
    case "--mode" :: _ => throw new IllegalArgumentException("После --mode нужны имя режима и запрос")
    case query => (SearchMode.Baseline, query.mkString(" "))
