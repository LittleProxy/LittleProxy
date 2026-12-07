package org.littleshoot.proxy;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;
import org.littleshoot.proxy.test.EnableThreadDump;

/**
 * Regression test for #53: after the upstream server failed to answer a request (it closed the
 * connection, so the client got a 502, or it stayed silent, so the client got a 504), the idle
 * keep-alive client connection was never closed. The client had read more recently than the server,
 * and the client's idle timeout only hung up when the server had read at least as recently.
 */
@Tag("slow-test")
@EnableThreadDump
final class IdleClientAfterUnansweredRequestTest {

  private static final String UPSTREAM_HOST = "127.0.0.1";
  private static final int IDLE_TIMEOUT_SECONDS = 1;

  /** Long enough for several idle timeouts, short enough not to hang the build on a regression. */
  private static final int CLIENT_READ_TIMEOUT_MILLIS = 8000;

  private final ServerSocket upstream =
      new ServerSocket(0, 50, InetAddress.getByName(UPSTREAM_HOST));

  /** How long the proxy takes to hand a 504 to the client, see {@link SlowResponses}. */
  private volatile long gatewayTimeoutDelayMillis;

  /** How long the proxy takes to hand a server's 200 to the client, see {@link SlowResponses}. */
  private volatile long okDelayMillis;

  private final HttpProxyServer proxyServer =
      DefaultHttpProxyServer.bootstrap()
          .withPort(0)
          .withIdleConnectionTimeout(IDLE_TIMEOUT_SECONDS)
          .withFiltersSource(new SlowResponses())
          .start();

  /** Keeps the upstream socket open until the test ends, for the cases where it must not close. */
  private final CountDownLatch testFinished = new CountDownLatch(1);

  IdleClientAfterUnansweredRequestTest() throws IOException {}

  @AfterEach
  void tearDown() throws IOException {
    testFinished.countDown();
    try {
      proxyServer.abort();
    } finally {
      upstream.close();
    }
  }

  @Test
  void closesIdleClientAfterBadGatewayForServerClose() throws IOException {
    serveOneRequest((in, out) -> {});

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadStatusLine(client, get())).isEqualTo("HTTP/1.1 502 Bad Gateway");
      assertClosedByProxy(client);
    }
  }

  @Test
  void closesIdleClientAfterGatewayTimeout() throws IOException {
    serveOneRequest((in, out) -> awaitTestEnd());

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadStatusLine(client, get())).isEqualTo("HTTP/1.1 504 Gateway Timeout");
      assertClosedByProxy(client);
    }
  }

  /**
   * The 504 is answered from the server connection's idle timeout, which fires at about the same
   * time as the client's: both count from the moment the request was forwarded. The client must not
   * be closed while the 504 is on its way, after the request was marked as answered. Here the 504
   * takes longer than the idle timeout to reach the client, so that a client idle timeout in
   * between always fires.
   */
  @Test
  void keepsClientWhileGatewayTimeoutIsOnItsWay() throws IOException {
    gatewayTimeoutDelayMillis = IDLE_TIMEOUT_SECONDS * 1500L;
    serveOneRequest((in, out) -> awaitTestEnd());

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadStatusLine(client, get())).isEqualTo("HTTP/1.1 504 Gateway Timeout");
    }
  }

  /**
   * #875: a server's response is handled on the server's event loop, which marks the request as
   * answered, runs the response filters and only then writes to the client channel. The client must
   * not be closed by its idle timeout in between. Here the response arrives halfway through the
   * idle timeout and then spends a whole idle timeout in a filter, so the client's idle timeout
   * always fires while the response is on its way.
   */
  @Test
  void keepsClientWhileServerResponseIsOnItsWay() throws IOException {
    okDelayMillis = IDLE_TIMEOUT_SECONDS * 1000L;
    serveOneRequest(
        (in, out) -> {
          Thread.sleep(IDLE_TIMEOUT_SECONDS * 500L);
          write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadStatusLine(client, get())).isEqualTo("HTTP/1.1 200 OK");
      assertClosedByProxy(client);
    }
  }

  @Test
  void closesIdleClientAfterCompleteResponse() throws IOException {
    serveOneRequest(
        (in, out) -> {
          write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadStatusLine(client, get())).isEqualTo("HTTP/1.1 200 OK");
      assertClosedByProxy(client);
    }
  }

  @Test
  void closesClientAfterGatewayTimeoutInTheMiddleOfTheRequestBody() throws IOException {
    serveOneRequest((in, out) -> awaitTestEnd());

    try (Socket client = connectToProxy()) {
      // only 10 of the 100 announced body bytes: the client is stalled mid-body when the 504 goes
      // out, and the rest of the body could not be parsed as a new request
      String request = requestHead("POST") + "Content-Length: 100\r\n\r\n0123456789";
      assertThat(sendAndReadStatusLine(client, request)).isEqualTo("HTTP/1.1 504 Gateway Timeout");
      assertClosedByProxy(client);
    }
  }

  /**
   * A {@code 100 Continue} does not answer the request: the client still waits for the final
   * response, so its idle timeout must leave it to the server connection's, which answers 504.
   */
  @Test
  void respondsGatewayTimeoutAfterContinue() throws IOException {
    serveOneRequest(
        (in, out) -> {
          write(out, "HTTP/1.1 100 Continue\r\n\r\n");
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      String request = requestHead("POST") + "Expect: 100-continue\r\nContent-Length: 10\r\n\r\n";
      assertThat(sendAndReadStatusLine(client, request)).isEqualTo("HTTP/1.1 100 Continue");
      assertThat(sendAndReadStatusLine(client, "0123456789"))
          .isEqualTo("HTTP/1.1 504 Gateway Timeout");
      assertClosedByProxy(client);
    }
  }

  /** Like #53, but after a {@code 100 Continue}: the client must still learn about the close. */
  @Test
  void respondsBadGatewayWhenServerClosesAfterContinue() throws IOException {
    serveOneRequest(
        (in, out) -> {
          write(out, "HTTP/1.1 100 Continue\r\n\r\n");
          in.readNBytes(10);
        });

    try (Socket client = connectToProxy()) {
      String request = requestHead("POST") + "Expect: 100-continue\r\nContent-Length: 10\r\n\r\n";
      assertThat(sendAndReadStatusLine(client, request)).isEqualTo("HTTP/1.1 100 Continue");
      assertThat(sendAndReadStatusLine(client, "0123456789")).isEqualTo("HTTP/1.1 502 Bad Gateway");
      assertClosedByProxy(client);
    }
  }

  /**
   * Delays handing a 504 to the client by {@link #gatewayTimeoutDelayMillis}, and a 200 by {@link
   * #okDelayMillis}. The delay runs after the proxy marked the request as answered, and before the
   * response is written.
   */
  private final class SlowResponses extends HttpFiltersSourceAdapter {
    @Override
    public HttpFilters filterRequest(HttpRequest originalRequest, ChannelHandlerContext ctx) {
      return new HttpFiltersAdapter(originalRequest, ctx) {
        @Override
        public HttpObject proxyToClientResponse(HttpObject httpObject) {
          if (httpObject instanceof HttpResponse
              && ((HttpResponse) httpObject).status().equals(HttpResponseStatus.GATEWAY_TIMEOUT)) {
            sleep(gatewayTimeoutDelayMillis);
          } else if (httpObject instanceof HttpResponse
              && ((HttpResponse) httpObject).status().equals(HttpResponseStatus.OK)) {
            sleep(okDelayMillis);
          }
          return httpObject;
        }
      };
    }
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** What the upstream server does after reading the request headers. */
  @FunctionalInterface
  private interface Upstream {
    void serve(InputStream in, OutputStream out) throws IOException, InterruptedException;
  }

  /**
   * Accepts one connection, reads the request headers and runs {@code upstreamBehaviour}. Closes
   * the connection when it returns.
   */
  private void serveOneRequest(Upstream upstreamBehaviour) {
    Thread thread =
        new Thread(
            () -> {
              try (Socket socket = upstream.accept()) {
                readHeaders(socket.getInputStream());
                upstreamBehaviour.serve(socket.getInputStream(), socket.getOutputStream());
              } catch (IOException | InterruptedException ignored) {
                // the test fails on the client side
              }
            },
            "upstream");
    thread.setDaemon(true);
    thread.start();
  }

  /** Keeps the upstream connection open without answering until the test ends. */
  private void awaitTestEnd() throws InterruptedException {
    testFinished.await(30, TimeUnit.SECONDS);
  }

  private static void write(OutputStream out, String data) throws IOException {
    out.write(data.getBytes(US_ASCII));
    out.flush();
  }

  private Socket connectToProxy() throws IOException {
    Socket client = new Socket(UPSTREAM_HOST, proxyServer.getListenAddress().getPort());
    client.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
    return client;
  }

  /** A keep-alive GET to the upstream through the proxy. */
  private String get() {
    return requestHead("GET") + "\r\n";
  }

  /** The request line and Host header of a request to the upstream, without the closing CRLF. */
  private String requestHead(String method) {
    String target = UPSTREAM_HOST + ":" + upstream.getLocalPort();
    return method + " http://" + target + "/ HTTP/1.1\r\nHost: " + target + "\r\n";
  }

  /**
   * Sends {@code data} to the proxy, reads the head of the next response and returns its status
   * line. The body, if any, is left unread.
   */
  private static String sendAndReadStatusLine(Socket client, String data) throws IOException {
    write(client.getOutputStream(), data);

    StringBuilder head = new StringBuilder();
    InputStream in = client.getInputStream();
    for (int b = in.read(); b >= 0; b = in.read()) {
      head.append((char) b);
      if (head.indexOf("\r\n\r\n") >= 0) {
        break;
      }
    }
    int endOfStatusLine = head.indexOf("\r\n");
    return endOfStatusLine < 0 ? head.toString() : head.substring(0, endOfStatusLine);
  }

  /** Reads (and drops) the rest of the response until the proxy closes the idle connection. */
  private static void assertClosedByProxy(Socket client) throws IOException {
    InputStream in = client.getInputStream();
    byte[] buffer = new byte[1024];
    try {
      while (in.read(buffer) >= 0) {
        // drain
      }
    } catch (SocketTimeoutException e) {
      throw new AssertionError(
          "the proxy did not close the idle client connection within "
              + CLIENT_READ_TIMEOUT_MILLIS
              + " ms",
          e);
    }
  }

  private static void readHeaders(InputStream in) throws IOException {
    int matched = 0;
    byte[] end = "\r\n\r\n".getBytes(US_ASCII);
    while (matched < end.length) {
      int b = in.read();
      if (b < 0) {
        return;
      }
      matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
    }
  }
}
