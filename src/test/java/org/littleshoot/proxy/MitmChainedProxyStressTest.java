package org.littleshoot.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.extras.TestMitmManager;

/**
 * Stress test for the topology used by Selenide: a MITM proxy chained to another MITM proxy, with
 * many fresh HTTPS clients (each doing CONNECT + TLS + GET) running concurrently. Looks for
 * intermittent hangs in the chained-proxy CONNECT / MITM handshake.
 */
@Tag("slow-test")
public class MitmChainedProxyStressTest extends BaseChainedProxyTest {
  private static final int ITERATIONS = Integer.getInteger("stress.iterations", 50);
  private static final int THREADS = Integer.getInteger("stress.threads", 8);

  @Override
  protected void setUp() {
    upstreamProxy = upstreamProxy().withManInTheMiddle(new TestMitmManager()).start();
    proxyServer =
        bootstrapProxy()
            .withName("Downstream")
            .withPort(0)
            .withChainProxyManager(chainedProxyManager())
            .withManInTheMiddle(new TestMitmManager())
            .withFiltersSource(
                new HttpFiltersSourceAdapter() {
                  @Override
                  public int getMaximumRequestBufferSizeInBytes() {
                    // enables HttpObjectAggregator, so CONNECT arrives as a ref-counted
                    // FullHttpRequest
                    return 10 * 1024 * 1024;
                  }
                })
            .start();
  }

  @Override
  protected boolean isMITM() {
    return true;
  }

  @Test
  void manyConcurrentHttpsRequestsThroughMitmChain() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    List<Future<Long>> futures = new ArrayList<>();
    for (int i = 0; i < ITERATIONS; i++) {
      futures.add(
          pool.submit(
              () -> {
                long start = System.nanoTime();
                ResponseInfo r =
                    httpGetWithApacheClient(httpsWebHost, DEFAULT_RESOURCE, true, false);
                assertThat(r.getStatusCode()).isEqualTo(200);
                return (System.nanoTime() - start) / 1_000_000;
              }));
    }
    int failures = 0;
    long max = 0;
    for (int i = 0; i < futures.size(); i++) {
      try {
        max =
            Math.max(
                max,
                futures.get(i).get(Integer.getInteger("stress.timeoutSec", 120), TimeUnit.SECONDS));
      } catch (Exception e) {
        failures++;
        logger().error("Iteration {} failed: {}", i, e.toString());
      }
    }
    pool.shutdownNow();
    logger()
        .info(
            "STRESS RESULT: {} iterations, {} failures, slowest success {} ms",
            ITERATIONS,
            failures,
            max);
    assertThat(failures).as("failed iterations").isZero();
  }
}
