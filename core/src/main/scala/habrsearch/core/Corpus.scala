package habrsearch.core

import io.circe.{Decoder, Encoder}
import io.circe.parser.decode

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using

final case class Passage(id: String, ordinal: Int, kind: String, text: String, section: Option[String])
    derives Decoder, Encoder.AsObject

final case class CorpusArticle(
    id: String,
    canonical_url: String,
    title: String,
    body: String,
    code_blocks: Vector[String],
    hubs: Vector[String],
    tags: Vector[String],
    author: Option[String],
    published_at: String,
    fetched_at: String,
    rating: Option[Long],
    views: Option[Long],
    bookmarks: Option[Long],
    comments_count: Option[Long],
    passages: Vector[Passage],
    content_hash: String
) derives Decoder

object Corpus:
  def read[A](path: Path)(use: Iterator[CorpusArticle] => A): A =
    Using.resource(Files.lines(path)) { lines =>
      use(lines.iterator().asScala.zipWithIndex.map { (line, offset) =>
        decode[CorpusArticle](line).fold(
          error => throw new IllegalArgumentException(s"$path:${offset + 1}: ${error.getMessage}", error),
          identity
        )
      })
    }
