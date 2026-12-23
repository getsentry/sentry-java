import io.sentry.ITransaction;
import io.sentry.Sentry;
import io.sentry.TransactionOptions;

/** Test app for the Spotlight job in .github/workflows/spotlight.yml. */
public class App {
  public static void main(String[] args) throws InterruptedException {
    double rate = Double.parseDouble(System.getenv("TEST_SAMPLE_RATE"));
    String spotlight = System.getenv("TEST_SPOTLIGHT");
    Sentry.init(
        options -> {
          options.setEnableExternalConfiguration(true);
          options.setSampleRate(rate);
          options.setTracesSampleRate(rate);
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
      transaction.finish();
      Sentry.flush(5000);
    }
    Sentry.close();
  }
}
