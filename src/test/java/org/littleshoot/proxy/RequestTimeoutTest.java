package org.littleshoot.proxy;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpRequest;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;
import org.littleshoot.proxy.test.EnableThreadDump;

/** Tests {@link HttpFilters#requestTimeout()} (#55). */
@Tag("slow-test")
@EnableThreadDump
final class RequestTimeoutTest {

  private static final String UPSTREAM_HOST = "127.0.0.1";
  private static final Duration REQUEST_TIMEOUT = Duration.ofMillis(500);

  /** Much longer than the request timeout, so that only the request timeout can fire. */
  private static final int IDLE_TIMEOUT_SECONDS = 30;

  private static final int CLIENT_READ_TIMEOUT_MILLIS = 5000;

  private final ServerSocket upstream =
      new ServerSocket(0, 50, InetAddress.getByName(UPSTREAM_HOST));

  /** What the filters return from {@link HttpFilters#requestTimeout()}. */
  @Nullable private volatile Duration requestTimeout = REQUEST_TIMEOUT;

  private final AtomicInteger responseTimedOutCalls = new AtomicInteger();

  private final HttpProxyServer proxyServer =
      DefaultHttpProxyServer.bootstrap()
          .withPort(0)
          .withIdleConnectionTimeout(IDLE_TIMEOUT_SECONDS)
          .withFiltersSource(new RequestTimeoutFilters(0))
          .start();

  /** Keeps the upstream socket open until the test ends, for the cases where it must not close. */
  private final CountDownLatch testFinished = new CountDownLatch(1);

  RequestTimeoutTest() throws IOException {}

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
  void respondsGatewayTimeoutWhenServerDoesNotAnswerInTime() throws IOException {
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      long start = System.nanoTime();
      String head = sendAndReadHead(client, get());
      long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

      assertThat(head).startsWith("HTTP/1.1 504 Gateway Timeout\r\n");
      assertThat(head).containsIgnoringCase("\r\nConnection: close\r\n");
      assertThat(elapsedMillis).isBetween(REQUEST_TIMEOUT.toMillis() - 50, 3000L);
      assertThat(responseTimedOutCalls).hasValue(1);
      assertClosedByProxy(client);
    }
  }

  /** The time counts from the request headers, so it includes sending the request body. */
  @Test
  void respondsGatewayTimeoutWhileClientIsStillSendingTheBody() throws IOException {
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      String head = requestHead("POST") + "Content-Length: 100\r\n\r\n0123456789";
      assertThat(sendAndReadHead(client, head)).startsWith("HTTP/1.1 504 Gateway Timeout\r\n");
      assertClosedByProxy(client);
    }
  }

  @Test
  void closesClientWhenResponseIsStillOnItsWay() throws IOException {
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          // only 10 of the 100 announced body bytes
          write(out, "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n0123456789");
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      long start = System.nanoTime();
      assertThat(sendAndReadHead(client, get())).startsWith("HTTP/1.1 200 OK\r\n");
      assertClosedByProxy(client);
      long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

      assertThat(elapsedMillis).isBetween(REQUEST_TIMEOUT.toMillis() - 50, 3000L);
      assertThat(responseTimedOutCalls).hasValue(0);
    }
  }

  /** The timeout of a request that completed in time must not close the connection later. */
  @Test
  void keepsConnectionAfterResponseCompletedInTime() throws IOException {
    serveOneConnection(
        (in, out) -> {
          for (int i = 0; i < 2; i++) {
            readHeaders(in);
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
          }
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadHead(client, get())).startsWith("HTTP/1.1 200 OK\r\n");
      assertThat(readBody(client, 2)).isEqualTo("ok");

      sleep(REQUEST_TIMEOUT.toMillis() * 3);

      assertThat(sendAndReadHead(client, get())).startsWith("HTTP/1.1 200 OK\r\n");
      assertThat(readBody(client, 2)).isEqualTo("ok");
      assertThat(responseTimedOutCalls).hasValue(0);
    }
  }

  @Test
  void noTimeoutByDefault() throws IOException {
    requestTimeout = null;
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          Thread.sleep(REQUEST_TIMEOUT.toMillis() * 3);
          write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadHead(client, get())).startsWith("HTTP/1.1 200 OK\r\n");
      assertThat(readBody(client, 2)).isEqualTo("ok");
    }
  }

  /** For CONNECT, the timeout covers establishing the tunnel, not the tunnel itself. */
  @Test
  void doesNotLimitTunnel() throws IOException {
    serveOneConnection(
        (in, out) -> {
          // echo
          for (int b = in.read(); b >= 0; b = in.read()) {
            out.write(b);
            out.flush();
          }
        });

    try (Socket client = connectToProxy()) {
      String target = UPSTREAM_HOST + ":" + upstream.getLocalPort();
      String connect = "CONNECT " + target + " HTTP/1.1\r\nHost: " + target + "\r\n\r\n";
      assertThat(sendAndReadHead(client, connect)).startsWith("HTTP/1.1 200 ");

      sleep(REQUEST_TIMEOUT.toMillis() * 3);

      write(client.getOutputStream(), "ping");
      assertThat(readBody(client, 4)).isEqualTo("ping");
    }
  }

  /**
   * A buffered request reaches the filters only once its whole body has arrived. The time the
   * upload took still counts: here it took longer than the timeout, so the request times out right
   * away, although the server answers well within the timeout counted from the end of the upload.
   */
  @Test
  void countsUploadTimeOfBufferedRequest() throws IOException {
    HttpProxyServer bufferingProxy =
        DefaultHttpProxyServer.bootstrap()
            .withPort(0)
            .withIdleConnectionTimeout(IDLE_TIMEOUT_SECONDS)
            .withFiltersSource(new RequestTimeoutFilters(1024))
            .start();
    try {
      serveOneConnection(
          (in, out) -> {
            readHeaders(in);
            in.readNBytes(10);
            Thread.sleep(REQUEST_TIMEOUT.toMillis() / 2);
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            awaitTestEnd();
          });

      try (Socket client = new Socket(UPSTREAM_HOST, bufferingProxy.getListenAddress().getPort())) {
        client.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
        write(client.getOutputStream(), requestHead("POST") + "Content-Length: 10\r\n\r\n01234");
        sleep(REQUEST_TIMEOUT.toMillis() * 2);

        assertThat(sendAndReadHead(client, "56789")).startsWith("HTTP/1.1 504 Gateway Timeout\r\n");
        assertClosedByProxy(client);
      }
    } finally {
      bufferingProxy.abort();
    }
  }

  /**
   * Each pipelined request has its own timer: reading the second request must not stop the first
   * one's, and completing the first must not stop the second one's.
   */
  @Test
  void timesOutPipelinedRequestAfterEarlierOneCompleted() throws IOException {
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          readHeaders(in);
          // answers only the first request
          write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadHead(client, get() + get())).startsWith("HTTP/1.1 200 OK\r\n");
      assertThat(readBody(client, 2)).isEqualTo("ok");
      // a 504 now would be taken for the response to the second request, but the proxy can't tell
      // whether the first one's response has been read: it just closes
      assertClosedByProxy(client);
    }
  }

  /**
   * A client that stopped reading can't hold a timed-out response open: the proxy must close the
   * connection without waiting for its pending output to drain, which would never happen.
   */
  @Test
  void closesClientThatStoppedReading() throws InterruptedException, IOException {
    CountDownLatch upstreamClosed = new CountDownLatch(1);
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          write(out, "HTTP/1.1 200 OK\r\nContent-Length: 1000000000\r\n\r\n");
          byte[] chunk = new byte[64 * 1024];
          try {
            while (testFinished.getCount() > 0) {
              out.write(chunk);
            }
          } catch (IOException e) {
            // the proxy closed the server connection, which it only does when the client is closed
            upstreamClosed.countDown();
          }
        });

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadHead(client, get())).startsWith("HTTP/1.1 200 OK\r\n");
      // don't read any further
      assertThat(upstreamClosed.await(CLIENT_READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
          .as("the proxy closed the connections")
          .isTrue();
    }
  }

  private final class RequestTimeoutFilters extends HttpFiltersSourceAdapter {
    private final int requestBufferSize;

    private RequestTimeoutFilters(int requestBufferSize) {
      this.requestBufferSize = requestBufferSize;
    }

    @Override
    public int getMaximumRequestBufferSizeInBytes() {
      return requestBufferSize;
    }

    @Override
    public HttpFilters filterRequest(HttpRequest originalRequest, ChannelHandlerContext ctx) {
      return new HttpFiltersAdapter(originalRequest, ctx) {
        @Override
        public @Nullable Duration requestTimeout() {
          return requestTimeout;
        }

        @Override
        public void serverToProxyResponseTimedOut() {
          responseTimedOutCalls.incrementAndGet();
        }
      };
    }
  }

  /** What the upstream server does with a connection. */
  @FunctionalInterface
  private interface Upstream {
    void serve(InputStream in, OutputStream out) throws IOException, InterruptedException;
  }

  /** Accepts one connection and runs {@code upstreamBehaviour}. Closes it when it returns. */
  private void serveOneConnection(Upstream upstreamBehaviour) {
    Thread thread =
        new Thread(
            () -> {
              try (Socket socket = upstream.accept()) {
                upstreamBehaviour.serve(socket.getInputStream(), socket.getOutputStream());
              } catch (IOException | InterruptedException ignored) {
                // the test fails on the client side
              }
            },
            "upstream");
    thread.setDaemon(true);
    thread.start();
  }

  /** Keeps the upstream connection open until the test ends. */
  private void awaitTestEnd() throws InterruptedException {
    testFinished.await(30, TimeUnit.SECONDS);
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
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

  /** Sends {@code data} to the proxy and returns the head of the next response, body unread. */
  private static String sendAndReadHead(Socket client, String data) throws IOException {
    write(client.getOutputStream(), data);

    StringBuilder head = new StringBuilder();
    InputStream in = client.getInputStream();
    for (int b = in.read(); b >= 0; b = in.read()) {
      head.append((char) b);
      if (head.indexOf("\r\n\r\n") >= 0) {
        break;
      }
    }
    return head.toString();
  }

  private static String readBody(Socket client, int length) throws IOException {
    return new String(client.getInputStream().readNBytes(length), US_ASCII);
  }

  /** Reads (and drops) the rest of the response until the proxy closes the connection. */
  private static void assertClosedByProxy(Socket client) throws IOException {
    InputStream in = client.getInputStream();
    byte[] buffer = new byte[1024];
    try {
      while (in.read(buffer) >= 0) {
        // drain
      }
    } catch (SocketTimeoutException e) {
      throw new AssertionError(
          "the proxy did not close the client connection within "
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
