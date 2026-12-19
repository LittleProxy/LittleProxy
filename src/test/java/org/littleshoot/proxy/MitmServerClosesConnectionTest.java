package org.littleshoot.proxy;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.http.HttpHeaders;
import org.apache.http.HttpHost;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.littleshoot.proxy.extras.TestMitmManager;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;

/**
 * Regression test for #25: with MITM, a server's {@code Connection: close} makes the proxy close
 * the client connection too, so the client must be told about it instead of getting an unexpected
 * EOF on its next request.
 */
@Timeout(30)
final class MitmServerClosesConnectionTest {

  private final WireMockServer mockServer =
      new WireMockServer(options().dynamicPort().dynamicHttpsPort());

  private final AtomicInteger clientConnections = new AtomicInteger();

  private final HttpProxyServer proxyServer =
      DefaultHttpProxyServer.bootstrap()
          .withPort(0)
          .withManInTheMiddle(new TestMitmManager())
          .plusActivityTracker(
              new ActivityTrackerAdapter() {
                @Override
                public void clientConnected(FlowContext flowContext) {
                  clientConnections.incrementAndGet();
                }
              })
          .start();

  @AfterEach
  void tearDown() {
    try {
      proxyServer.abort();
    } finally {
      mockServer.stop();
    }
  }

  @Test
  void tellsClientConnectionWillCloseWhenServerClosesIt() throws IOException {
    startServer(okResponse().withHeader(HttpHeaders.CONNECTION, "close"));

    try (CloseableHttpClient client = createClient()) {
      for (int i = 1; i <= 2; i++) {
        HttpResponse response = execute(client);

        assertThat(response.getStatusLine().getStatusCode()).as("request %d", i).isEqualTo(200);
        assertThat(response.getFirstHeader(HttpHeaders.CONNECTION))
            .as("request %d", i)
            .isNotNull()
            .extracting(header -> header.getValue())
            .isEqualTo("close");
        assertThat(EntityUtils.toString(response.getEntity())).isEqualTo("success");
      }
    }
    assertThat(clientConnections.get())
        .as("the client must open a new connection after each closed one")
        .isEqualTo(2);
  }

  @Test
  void doesNotAddConnectionCloseWhenServerKeepsConnectionAlive() throws IOException {
    startServer(okResponse());

    try (CloseableHttpClient client = createClient()) {
      for (int i = 1; i <= 2; i++) {
        HttpResponse response = execute(client);

        assertThat(response.getStatusLine().getStatusCode()).as("request %d", i).isEqualTo(200);
        assertThat(response.getFirstHeader(HttpHeaders.CONNECTION)).as("request %d", i).isNull();
        assertThat(EntityUtils.toString(response.getEntity())).isEqualTo("success");
      }
    }
    assertThat(clientConnections.get())
        .as("both requests must go over the same client connection")
        .isEqualTo(1);
  }

  private static ResponseDefinitionBuilder okResponse() {
    return aResponse().withStatus(200).withHeader("Content-Length", "7").withBody("success");
  }

  private void startServer(ResponseDefinitionBuilder response) {
    mockServer.start();
    mockServer.stubFor(get(urlEqualTo("/success")).willReturn(response));
  }

  private CloseableHttpClient createClient() {
    return TestUtils.buildHttpClient(
        true, true, proxyServer.getListenAddress().getPort(), null, null);
  }

  private HttpResponse execute(CloseableHttpClient client) throws IOException {
    HttpGet request = new HttpGet("/success");
    request.setConfig(TestUtils.REQUEST_TIMEOUT_CONFIG);
    return client.execute(new HttpHost("localhost", mockServer.httpsPort(), "https"), request);
  }
}
