package habrsearch.scraper

import io.circe.{ACursor, Encoder}
import io.circe.parser.parse as parseJson
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import scala.jdk.CollectionConverters.*
import scala.util.Try

object HabrUrl:
  private val article = "/ru/(?:companies/[a-zA-Z0-9_-]+/)?articles/([0-9]+)/?".r
  private val hubLink = "/ru/hubs/([a-zA-Z0-9_-]+)/?".r
  private val hub = "/ru/hubs/[a-zA-Z0-9_-]+/articles/(?:top/(?:alltime|year)/)?(?:page[0-9]+/)?".r
  val robots = URI.create("https://habr.com/robots.txt")

  def trusted(uri: URI): Boolean =
    uri.getScheme == "https" && uri.getHost == "habr.com" &&
      uri.getRawUserInfo == null && (uri.getPort == -1 || uri.getPort == 443)

  def articleId(uri: URI): Option[String] =
    if !trusted(uri) then None
    else uri.getPath match
      case article(id) => Some(id)
      case _ => None

  def hubSlug(path: String): Option[String] = path match
    case hubLink(slug) => Some(slug)
    case _ => None

  def isHub(uri: URI): Boolean = trusted(uri) && hub.matches(uri.getPath)

  def clean(uri: URI): URI = URI.create(s"https://habr.com${uri.getRawPath}")

case class Passage(id: String, ordinal: Int, kind: String, text: String, section: Option[String]) derives Encoder.AsObject

case class Article(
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
    views_display: Option[String],
    bookmarks: Option[Long],
    comments_count: Option[Long],
    passages: Vector[Passage],
    schema_version: String,
    parser_version: String,
    raw_path: String,
    content_hash: String,
    lang: String
) derives Encoder.AsObject

object ArticleParser:
  private val statePrefix = "window.__PINIA_STATE__="
  private val headings = Set("h2", "h3", "h4", "h5", "h6")
  def hash(bytes: Array[Byte]): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

  def parse(
      html: String,
      source: URI,
      fetchedAt: Instant,
      rawPath: String
  ): Either[String, Article] =
    val page = Jsoup.parse(html, source.toString)
    val canonical = selected(page, "link[rel=canonical]")
      .flatMap(link => Try(source.resolve(link.attr("href"))).toOption)
      .getOrElse(source)
    val content = Option(page.selectFirst("#post-content-body"))
    val lang = content.flatMap(node => Option(node.closest("[lang]")))
      .map(_.attr("lang")).getOrElse("")
    for
      id <- HabrUrl.articleId(canonical).filter(HabrUrl.articleId(source).contains)
        .toRight("канонический URL не соответствует статье")
      root <- content.toRight("отсутствует контейнер текста")
      _ <- Either.cond(lang == "ru", (), s"язык статьи: '$lang'")
      title <- selected(page, "article h1").map(_.text()).filter(_.nonEmpty)
        .toRight("отсутствует заголовок статьи")
      published <- selected(page, ".tm-article-presenter__header time[datetime], article time[datetime]")
        .flatMap(time => Try(Instant.parse(time.attr("datetime"))).toOption)
        .toRight("отсутствует корректная дата публикации")
      passages = extractPassages(root, id)
      body = passages.filter(_.kind == "prose").map(_.text).mkString("\n\n")
      _ <- Either.cond(body.length >= 1000, (), s"текста меньше 1000 знаков: ${body.length}")
    yield
      val statistics = articleStatistics(page, id)
      val viewsCounter = selected(page, ".tm-article-presenter__header .views-counter .tm-icon-counter__value")
      def stat(key: String): Option[Long] = statistics.flatMap(_.get[Long](key).toOption)
      val hubs = page.select(".tm-publication-hub__link").asScala.toVector
        .flatMap(link => HabrUrl.hubSlug(link.attr("href"))).distinct
      val domTags = page.select("a[href^=/ru/search/][href*=target_type=posts], .tm-tags-list__link, .tags-list__link")
        .asScala.toVector.map(_.text())
      val metaTags = selected(page, "meta[name=keywords]").toVector.flatMap(_.attr("content").split(","))
      val normalized = body.replaceAll("(?U)\\s+", " ").toLowerCase(java.util.Locale.ROOT)
      Article(
        id, HabrUrl.clean(canonical).toString, title, body,
        passages.filter(_.kind == "code").map(_.text), hubs,
        (if domTags.nonEmpty then domTags else metaTags).map(_.trim).filter(_.nonEmpty).distinct,
        selected(page, ".tm-article-presenter__header .tm-user-info__username").map(_.text()),
        published.toString, fetchedAt.toString,
        selected(page, ".tm-votes-lever_appearance-article .tm-votes-lever__score-counter")
          .flatMap(node => number(node.text())).orElse(stat("score")),
        stat("readingCount").orElse(viewsCounter.flatMap(node => number(node.attr("title")).orElse(number(node.text())))),
        viewsCounter.map(_.text()),
        selected(page, ".bookmarks-button .counter").flatMap(node => number(node.text())).orElse(stat("favoritesCount")),
        selected(page, ".article-comments-counter-link .value").flatMap(node => number(node.text())).orElse(stat("commentsCount")),
        passages, "1", "2", rawPath, hash(normalized.getBytes(UTF_8)), lang
      )

  private def articleStatistics(page: Element, id: String): Option[ACursor] =
    page.select("script:not([src])").asScala.iterator.map(_.data().trim)
      .find(_.startsWith(statePrefix))
      .flatMap { script =>
        val payload = script.stripPrefix(statePrefix)
        // Habr appends its script cleanup handler after the serialized state.
        val suffix = payload.lastIndexOf(";(function")
        val json = if suffix >= 0 then payload.take(suffix) else payload.stripSuffix(";")
        parseJson(json).toOption.map(_.hcursor.downField("articlesList")
          .downField("articlesList").downField(id).downField("statistics"))
      }

  private def selected(root: Element, selector: String): Option[Element] =
    Option(root.selectFirst(selector))

  private def number(text: String): Option[Long] =
    text.replaceAll("[\\s\\u00a0\\u202f]", "").replace('−', '-').toLongOption

  private def extractPassages(root: Element, articleId: String): Vector[Passage] =
    root.select("script,style,noscript,iframe,nav,.tm-ad-banner").remove()
    val blocks = root.select("h2,h3,h4,h5,h6,p,li,pre,blockquote,tr,dt,dd,figcaption").asScala
    val passages = Vector.newBuilder[Passage]
    var currentSection = Option.empty[String]
    var ordinal = 0

    for block <- blocks do
      val tag = block.normalName()
      if block.parents().asScala.forall(_.normalName() != "pre") then
        if headings.contains(tag) then
          currentSection = Some(block.text()).filter(_.nonEmpty)
        val code = tag == "pre"
        val text =
          if code then Option(block.selectFirst("code")).getOrElse(block).wholeText()
          else
            val copy = block.clone()
            copy.select("p,li,pre,blockquote,tr,dt,dd,figcaption").remove()
            copy.text()
        if text.trim.nonEmpty then
          passages += Passage(s"$articleId-$ordinal", ordinal, if code then "code" else "prose", text, currentSection)
          ordinal += 1
    passages.result()
