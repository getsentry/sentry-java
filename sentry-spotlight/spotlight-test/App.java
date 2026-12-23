import io.sentry.BaggageHeader;
import io.sentry.ITransaction;
import io.sentry.Sentry;
import io.sentry.SentryTraceHeader;
import io.sentry.TransactionOptions;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;

/** Test app for the Spotlight job in .github/workflows/spotlight.yml. */
public class App {
  public static void main(String[] args) throws Exception {
    String rate = System.getenv("TEST_SAMPLE_RATE");
    String spotlight = System.getenv("TEST_SPOTLIGHT");
    Sentry.init(
        options -> {
          options.setEnableExternalConfiguration(true);
          if (rate != null) {
            options.setSampleRate(Double.valueOf(rate));
            options.setTracesSampleRate(Double.valueOf(rate));
          }
          options.getLogs().setEnabled(true);
          if (spotlight != null) {
            options.setEnableSpotlight(!spotlight.equals("false"));
            if (spotlight.startsWith("http")) {
              options.setSpotlightConnectionUrl(spotlight);
            }
          }
        });

    int rounds = Integer.parseInt(System.getenv("TEST_ROUNDS"));
    for (int round = 0; round < rounds; round++) {
      if (round > 0) {
        Thread.sleep(1000);
      }
      TransactionOptions options = new TransactionOptions();
      options.setBindToScope(true);
      ITransaction transaction = Sentry.startTransaction("test-span", "test", options);
      Sentry.captureException(new RuntimeException("test-error " + round));
      Sentry.logger().info("test-log");
      Sentry.metrics().count("test-metric", 1.0);
      sendRequest();
      transaction.finish();
      Sentry.flush(5000);
    }
    Sentry.close();
  }

  private static void sendRequest() throws IOException {
    URL url = URI.create(System.getenv("TEST_REQUEST_URL")).toURL();
    HttpURLConnection connection = (HttpURLConnection) url.openConnection();
    SentryTraceHeader sentryTrace = Sentry.getTraceparent();
    if (sentryTrace != null) {
      connection.setRequestProperty(sentryTrace.getName(), sentryTrace.getValue());
    }
    BaggageHeader baggage = Sentry.getBaggage();
    if (baggage != null) {
      connection.setRequestProperty(baggage.getName(), baggage.getValue());
    }
    connection.getResponseCode();
    connection.disconnect();
  }
}
