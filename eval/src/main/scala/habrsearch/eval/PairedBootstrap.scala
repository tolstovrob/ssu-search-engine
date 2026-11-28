package habrsearch.eval

import io.circe.Encoder
import scala.util.Random

private final case class PairedDelta(
    queries: Int, mean: Double, lower95: Double, upper95: Double, samples: Int
) derives Encoder.AsObject

private object PairedBootstrap:
  def compare(deltas: Vector[Double]): Option[PairedDelta] =
    if deltas.size < 2 then None
    else
      val count = 10000
      val random = new Random(42)
      val estimates = Array.fill(count) {
        var total = 0.0
        var sampled = 0
        while sampled < deltas.size do
          total += deltas(random.nextInt(deltas.size))
          sampled += 1
        total / deltas.size
      }
      java.util.Arrays.sort(estimates)
      def percentile(p: Double): Double = estimates(math.ceil(count * p).toInt - 1)
      Some(PairedDelta(deltas.size, deltas.sum / deltas.size, percentile(0.025), percentile(0.975), count))
