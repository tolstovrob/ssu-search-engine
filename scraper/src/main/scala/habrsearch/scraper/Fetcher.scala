package habrsearch.scraper

import crawlercommons.robots.SimpleRobotRulesParser
import org.jsoup.Jsoup

import java.io.IOException
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.channels.FileChannel
import java.nio.file.attribute.FileTime
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.{Duration, Instant, ZonedDateTime}
import java.time.format.DateTimeFormatter
import scala.util.{Try, Using}

class CrawlStopped(message: String) extends IOException(message)
class PageSkipped(message: String) extends IOException(message)

final class Fetcher private (contact: String, checkpoint: Path):
  private val product = "HabrSearchPractice"
  private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
  private var nextRequest = Files.getLastModifiedTime(checkpoint).toInstant
  private var delayMillis = 10000L
  private val robots = loadRules()

  def html(uri: URI, accepts: URI => Boolean): Array[Byte] =
    val response = follow(uri, accepts, checkRules = true)
    val contentType = response.headers().firstValue("Content-Type").orElse("")
    if !contentType.startsWith("text/html") then
      throw new CrawlStopped(s"Ожидался HTML от ${response.uri()}, пришёл $contentType")
    val page = Jsoup.parse(new String(response.body(), UTF_8))
    val challenge = page.selectFirst("form[action*=captcha], #challenge-form, .g-recaptcha, .h-captcha") != null
    if challenge || page.title().matches("(?iu).*(captcha|just a moment|access denied).*") then
      throw new CrawlStopped(s"Сайт запросил проверку посетителя: ${response.uri()}")
    response.body()

  private def loadRules() =
    val response =
      try follow(HabrUrl.robots, _ == HabrUrl.robots, checkRules = false)
      catch case missing: PageSkipped => throw new CrawlStopped(s"Нет правил robots.txt: ${missing.getMessage}")
    val contentType = response.headers().firstValue("Content-Type").orElse("")
    val text = new String(response.body(), UTF_8)
    if !contentType.startsWith("text/plain") || !text.linesIterator.exists(_.trim.toLowerCase(java.util.Locale.ROOT).startsWith("user-agent:")) then
      throw new CrawlStopped("Не удалось получить текстовые правила robots.txt")
    val parser = new SimpleRobotRulesParser(Long.MaxValue, 20)
    val rules = parser.parseContent(HabrUrl.robots.toString, response.body(), contentType, java.util.List.of(product))
    delayMillis = math.max(10000L, rules.getCrawlDelay)
    schedule(Instant.now().plusMillis(delayMillis))
    rules

  private def follow(uri: URI, accepts: URI => Boolean, checkRules: Boolean, redirects: Int = 0): HttpResponse[Array[Byte]] =
    if !HabrUrl.trusted(uri) || !accepts(uri) then
      throw new CrawlStopped(s"URL вне области обхода: $uri")
    if checkRules && !robots.isAllowed(uri.toString) then throw new PageSkipped(s"robots.txt запрещает $uri")
    val response = request(uri)
    val status = response.statusCode()
    if Set(301, 302, 303, 307, 308).contains(status) then
      if redirects == 5 then throw new CrawlStopped(s"Слишком много перенаправлений: $uri")
      val location = response.headers().firstValue("Location")
      if location.isEmpty then throw new CrawlStopped(s"Перенаправление без Location: $uri")
      follow(uri.resolve(location.get()), accepts, checkRules, redirects + 1)
    else if status == 404 || status == 410 || status == 451 then throw new PageSkipped(s"HTTP $status: $uri")
    else if status != 200 then throw new CrawlStopped(s"HTTP $status: $uri")
    else response

  private def request(uri: URI, attempt: Int = 0): HttpResponse[Array[Byte]] =
    val waitMillis = Duration.between(Instant.now(), nextRequest).toMillis
    if waitMillis >= 0 then Thread.sleep(waitMillis + 1)
    val httpRequest = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
      .header("User-Agent", s"$product/0.1 (+mailto:$contact)").GET().build()
    schedule(Instant.now().plusMillis(delayMillis))
    val result =
      try Right(client.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray()))
      catch case error: IOException => Left(error)
    schedule(Instant.now().plusMillis(delayMillis))
    result match
      case Right(response) if response.statusCode() == 429 || response.statusCode() >= 500 =>
        val retryAfter = response.headers().firstValue("Retry-After").orElse("")
        backoff(attempt, retryAfter)
        if attempt < 3 then request(uri, attempt + 1) else response
      case Right(response) => response
      case Left(error) if attempt < 3 =>
        backoff(attempt, "")
        request(uri, attempt + 1)
      case Left(error) => throw new CrawlStopped(s"Сетевой сбой на $uri: ${error.getMessage}")

  private def backoff(attempt: Int, retryAfter: String): Unit =
    val now = Instant.now()
    val retryAt = retryAfter.toLongOption.filter(_ >= 0)
      .flatMap(seconds => Try(now.plusSeconds(seconds)).toOption)
      .orElse(Try(ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant).toOption)
    val fallback = now.plusSeconds(10L << attempt)
    schedule((Vector(nextRequest, fallback) ++ retryAt).max)

  private def schedule(instant: Instant): Unit =
    nextRequest = instant
    Files.setLastModifiedTime(checkpoint, FileTime.from(instant))

object Fetcher:
  def use[A](contact: => String)(run: ( => Fetcher) => A): A =
    val cache = Files.createDirectories(Path.of(sys.props("user.home"), ".cache", "habr-search"))
    val checkpoint = cache.resolve("habr.com.lock")
    Using.resource(FileChannel.open(checkpoint, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { channel =>
      val lock = Option(channel.tryLock()).getOrElse(throw new IllegalStateException("Обход Хабра уже запущен"))
      Using.resource(lock) { _ => run(new Fetcher(contact, checkpoint)) }
    }
