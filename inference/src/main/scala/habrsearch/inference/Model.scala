package habrsearch.inference

import ai.djl.huggingface.tokenizers.{Encoding, HuggingFaceTokenizer}
import ai.onnxruntime.{OnnxTensor, OrtEnvironment, OrtSession}

import java.io.OutputStream
import java.nio.file.{Files, Path}
import java.security.{DigestInputStream, MessageDigest}
import java.util.HexFormat
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[inference] object Model:
  val Dimension = 384

  def sha(path: Path): String =
    val digest = MessageDigest.getInstance("SHA-256")
    Using.resource(new DigestInputStream(Files.newInputStream(path), digest))(_.transferTo(OutputStream.nullOutputStream()))
    HexFormat.of().formatHex(digest.digest())

  def use[A](
      directory: Path, filename: String, threads: Int, maxLength: Int, family: String
  )(body: Model => A): A =
    val weights = directory.resolve(filename)
    val tokenizerPath = directory.resolve("tokenizer.json")
    val fingerprint = s"$family:${sha(weights)}:${sha(tokenizerPath)}"
    Using.Manager { use =>
      val tokenizer = use(HuggingFaceTokenizer.builder().optTokenizerPath(tokenizerPath)
        .optTruncation(true).optMaxLength(maxLength).optPadding(false).build())
      val counter = use(HuggingFaceTokenizer.builder().optTokenizerPath(tokenizerPath)
        .optTruncation(false).optPadding(false).build())
      val env = OrtEnvironment.getEnvironment()
      val options = use(new OrtSession.SessionOptions())
      options.setIntraOpNumThreads(threads)
      options.setInterOpNumThreads(1)
      val session = use(env.createSession(weights.toString, options))
      body(new Model(tokenizer, counter, env, session, fingerprint))
    }.get

private[inference] final class Model(
    tokenizer: HuggingFaceTokenizer,
    val counter: HuggingFaceTokenizer,
    environment: OrtEnvironment,
    session: OrtSession,
    val fingerprint: String
):
  private val inputNames = session.getInputNames.asScala.toSet
  require(Set("input_ids", "attention_mask").subsetOf(inputNames) &&
    inputNames.subsetOf(Set("input_ids", "attention_mask", "token_type_ids")), "Неизвестные входы ONNX")

  private def infer[A](encoded: Vector[Encoding], output: String)(collect: (AnyRef, Array[Array[Long]]) => A): A =
    require(encoded.nonEmpty, "Пустой пакет")
    val width = encoded.map(_.getIds.length).max
    val ids = encoded.map(_.getIds.padTo(width, 1L)).toArray
    val masks = encoded.map(_.getAttentionMask.padTo(width, 0L)).toArray
    val types = encoded.map(_.getTypeIds.padTo(width, 0L)).toArray
    val inputs = Map("input_ids" -> ids, "attention_mask" -> masks, "token_type_ids" -> types)
    Using.Manager { use =>
      val tensors = inputNames.iterator.map(name => name -> use(OnnxTensor.createTensor(environment, inputs(name)))).toMap
      val result = use(session.run(tensors.asJava, Set(output).asJava))
      collect(result.get(output).orElseThrow().getValue, masks)
    }.get

  def embeddings(texts: Vector[String]): Vector[Array[Float]] =
    infer(texts.map(text => tokenizer.encode(text)), "last_hidden_state") { (output, mask) =>
      val hidden = output.asInstanceOf[Array[Array[Array[Float]]]]
      require(hidden.length == texts.size, "Неверный размер ответа E5")
      hidden.indices.map { row =>
        val sum = new Array[Double](Model.Dimension)
        for token <- hidden(row).indices if mask(row)(token) == 1L do
          require(hidden(row)(token).length == Model.Dimension, "Неверная размерность E5")
          for column <- sum.indices do sum(column) += hidden(row)(token)(column)
        // The mean and sum have the same direction after L2 normalization.
        val norm = math.sqrt(sum.iterator.map(value => value * value).sum)
        require(norm.isFinite && norm > 0, "Некорректный вектор E5")
        sum.map(value => (value / norm).toFloat)
      }.toVector
    }

  def scores(query: String, passages: Vector[String], batch: Int): Vector[Float] =
    passages.grouped(batch).flatMap { group =>
      infer(group.map(passage => tokenizer.encode(query, passage)), "logits") { (output, _) =>
        val logits = output.asInstanceOf[Array[Array[Float]]]
        require(logits.length == group.size && logits.forall(row => row.length == 1 && row(0).isFinite),
          "Некорректные оценки BGE")
        logits.iterator.map(_(0)).toVector
      }
    }.toVector
