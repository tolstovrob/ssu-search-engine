package habrsearch.scraper

import java.net.URI
import java.nio.file.Files
import java.time.Instant

class ScraperSuite extends munit.FunSuite:
  private val url = URI.create("https://habr.com/ru/articles/42/")
  private val prose = "Многопоточная программа использует очередь для передачи задач. " * 22
  private val html = s"""<!doctype html><html lang="ru"><head>
    <link rel="canonical" href="/ru/companies/example/articles/42/">
    <meta name="keywords" content="scala, очереди">
    </head><body><nav>Меню сайта</nav><article>
      <div class="tm-article-presenter__header">
        <h1>Очереди задач</h1><time datetime="2025-09-01T08:00:00Z"></time>
        <a class="tm-user-info__username">author</a>
        <a class="tm-publication-hub__link" href="/ru/companies/example/articles/">Example</a>
        <a class="tm-publication-hub__link" href="/ru/hubs/java/">Java</a>
        <span class="views-counter"><span class="tm-icon-counter__value" title="12000">12K</span></span>
      </div>
      <div id="post-content-body"><h2>Практика</h2><p>$prose</p><pre><code>val x = 1
  val y = x &lt; 2</code></pre><blockquote><p>Один абзац цитаты.</p></blockquote></div>
      <div class="tm-votes-lever_appearance-article"><span class="tm-votes-lever__score-counter">−4</span></div>
      <a class="article-comments-counter-link"><span class="value">0</span></a>
      <section>Здесь начинается обсуждение</section>
    </article></body></html>"""

  test("extracts article metadata and ordered code/prose without sidebar or comment text") {
    val result = ArticleParser.parse(html, url, Instant.EPOCH, "raw/42.html")
      .fold(reason => fail(reason), identity)
    assertEquals(result.canonical_url, "https://habr.com/ru/companies/example/articles/42/")
    assertEquals(result.hubs, Vector("java"))
    assertEquals(result.tags, Vector("scala", "очереди"))
    assertEquals(result.views, Some(12000L))
    assertEquals(result.views_display, Some("12K"))
    assertEquals(result.rating, Some(-4L))
    assertEquals(result.comments_count, Some(0L))
    assertEquals(result.bookmarks, None)
    assertEquals(result.code_blocks, Vector("val x = 1\n  val y = x < 2"))
    assertEquals(result.passages.map(_.id), Vector("42-0", "42-1", "42-2", "42-3"))
    assertEquals(result.passages(2).section, Some("Практика"))
    assertEquals(result.body, s"Практика\n\n${prose.trim}\n\nОдин абзац цитаты.")
  }

  test("reads article statistics from the embedded state without confusing reach or author karma") {
    val source = html.replace("views-counter", "reach-counter")
      .replace("tm-votes-lever_appearance-article", "tm-votes-lever_appearance-karma")
      .replace("</head>", """<script>
        window.__PINIA_STATE__={"articlesList":{"articlesList":{"42":{"statistics":{"readingCount":578,"reach":13000,"score":12}}}}};(function(){}());
        </script></head>""")
    val result = ArticleParser.parse(source, url, Instant.EPOCH, "raw/42.html")
      .fold(reason => fail(reason), identity)
    assertEquals(result.views, Some(578L))
    assertEquals(result.views_display, None)
    assertEquals(result.rating, Some(12L))
  }

  test("resumes from an archived file and exports byte-identical JSONL offline") {
    val root = Files.createTempDirectory("habr-snapshot-test")
    try
      Snapshot.open(root) { snapshot =>
        snapshot.enqueue(Vector(url, url))
        Files.writeString(root.resolve("raw/42.html"), html)
      }
      Snapshot.open(root) { snapshot =>
        snapshot.fetch(fail("restart must reuse saved HTML without accessing the network"), 1)
        snapshot.writeJsonl()
      }
      val jsonl = root.resolve("articles.jsonl")
      val first = Files.readString(jsonl)
      Snapshot.open(root)(_.writeJsonl())
      assertEquals(Files.readString(jsonl), first)
      assertEquals(first.linesIterator.size, 1)
      assert(first.contains("\"id\":\"42\""))
    finally
      scala.util.Using.resource(Files.walk(root)) { paths =>
        paths.sorted(java.util.Comparator.reverseOrder()).forEach(path => Files.delete(path))
      }
  }

  test("skips a previous 451 checkpoint without making another request") {
    val root = Files.createTempDirectory("habr-unavailable-test")
    try
      Snapshot.open(root)(_.enqueue(Vector(url)))
      scala.util.Using.Manager { use =>
        val db = use(java.sql.DriverManager.getConnection(s"jdbc:sqlite:${root.resolve("queue.sqlite")}"))
        val update = use(db.createStatement())
        update.executeUpdate("UPDATE queue SET message = 'HTTP 451: unavailable' WHERE id = '42'")
      }.get
      Snapshot.open(root) { snapshot =>
        snapshot.fetch(fail("the blocked URL must stay offline"), 1)
        snapshot.writeJsonl()
      }
      assert(Files.readString(root.resolve("manifest.json")).contains("\"skipped_http\" : 1"))
    finally
      scala.util.Using.resource(Files.walk(root)) { paths =>
        paths.sorted(java.util.Comparator.reverseOrder()).forEach(path => Files.delete(path))
      }
  }
