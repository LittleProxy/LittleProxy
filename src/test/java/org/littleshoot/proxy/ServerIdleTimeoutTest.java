package org.littleshoot.proxy;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.netty.handler.codec.http.HttpRequest;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;
import org.littleshoot.proxy.test.SocketClientUtil;

/** What the client gets when the server doesn't answer a request within the idle timeout. */
@Tag("slow-test")
@Timeout(30)
final class ServerIdleTimeoutTest {

  private final WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());
  private HttpProxyServer proxyServer;

  @AfterEach
  void tearDown() {
    if (proxyServer != null) {
      proxyServer.abort();
    }
    server.stop();
  }

  /**
   * The client sends its next request as soon as it gets the 504. The close of the timed-out server
   * connection must not be taken for the close of the connection serving that next request.
   */
  @Test
  void nextRequestIsNotAnsweredWithBadGatewayForTheTimedOutConnection() throws IOException {
    server.stubFor(get(urlEqualTo("/slow")).willReturn(aResponse().withFixedDelay(10_000)));
    server.stubFor(get(urlEqualTo("/fast")).willReturn(aResponse().withBody("fast")));
    server.start();

    // Holds the server connection's event loop in the middle of handling the close, giving the
    // client time to get the 504 and send its next request, if the 504 is already out by then.
    CountDownLatch nextRequestReceived = new CountDownLatch(2);
    ActivityTracker slowDisconnect =
        new ActivityTrackerAdapter() {
          @Override
          public void requestReceivedFromClient(FlowContext flowContext, HttpRequest httpRequest) {
            nextRequestReceived.countDown();
          }

          @Override
          public void serverDisconnected(
              FullFlowContext flowContext, InetSocketAddress serverAddress) {
            try {
              nextRequestReceived.await(1, SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        };
    proxyServer =
        DefaultHttpProxyServer.bootstrap()
            .withPort(0)
            .withIdleConnectionTimeout(Duration.ofSeconds(2))
            .plusActivityTracker(slowDisconnect)
            .start();

    try (Socket client = SocketClientUtil.getSocketToProxyServer(proxyServer)) {
      client.setSoTimeout(10_000); // the idle timeout, plus the delay in slowDisconnect
      SocketClientUtil.writeStringToSocket(getRequest("/slow"), client);
      // nothing after the body: the timed-out request must not be answered twice
      assertThat(readResponse(client, "Gateway Timeout"))
          .startsWith("HTTP/1.1 504 ")
          .endsWith("Gateway Timeout");

      SocketClientUtil.writeStringToSocket(getRequest("/fast"), client);
      assertThat(readResponse(client, "fast")).startsWith("HTTP/1.1 200 ");
    }
  }

  /** The timeout must be reported even though the data written to the server is never flushed. */
  @Test
  void reportsTimeoutWhenServerStopsReadingTheRequest() throws Exception {
    CountDownLatch timedOut = new CountDownLatch(1);
    HttpFiltersSource filters =
        new HttpFiltersSourceAdapter() {
          @Override
          public HttpFilters filterRequest(HttpRequest originalRequest) {
            return new HttpFiltersAdapter(originalRequest) {
              @Override
              public void serverToProxyResponseTimedOut() {
                timedOut.countDown();
              }
            };
          }
        };
    proxyServer =
        DefaultHttpProxyServer.bootstrap()
            .withPort(0)
            .withIdleConnectionTimeout(Duration.ofSeconds(2))
            .withFiltersSource(filters)
            .start();

    // accepts connections (in its backlog), but never reads from them
    try (ServerSocket stalled = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Socket client = SocketClientUtil.getSocketToProxyServer(proxyServer)) {
      int bodySize = 64 * 1024 * 1024;
      String head =
          "POST http://127.0.0.1:%1$d/ HTTP/1.1\r\nHost: 127.0.0.1:%1$d\r\nContent-Length: %2$d\r\n\r\n";
      Thread uploader =
          new Thread(
              () -> {
                try {
                  SocketClientUtil.writeStringToSocket(
                      String.format(head, stalled.getLocalPort(), bodySize), client);
                  client.getOutputStream().write(new byte[bodySize]);
                } catch (IOException expected) {
                  // the proxy closes the connection in the middle of the upload
                }
              },
              "uploader");
      uploader.setDaemon(true);
      uploader.start();

      assertThat(timedOut.await(10, SECONDS)).isTrue();
    }
  }

  /**
   * Reads a response up to and including its body: it may arrive in several parts, and what is left
   * of it must not be taken for the start of the next response.
   */
  private static String readResponse(Socket client, String body) throws IOException {
    StringBuilder response = new StringBuilder();
    int headersEnd;
    do {
      response.append(SocketClientUtil.readStringFromSocket(client));
      headersEnd = response.indexOf("\r\n\r\n");
    } while (headersEnd < 0 || response.indexOf(body, headersEnd) < 0);
    return response.toString();
  }

  private String getRequest(String path) {
    return String.format(
        "GET http://localhost:%1$d%2$s HTTP/1.1\r\nHost: localhost:%1$d\r\n\r\n",
        server.port(), path);
  }
}
