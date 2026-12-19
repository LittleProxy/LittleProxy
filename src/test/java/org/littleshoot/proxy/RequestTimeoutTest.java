package org.littleshoot.proxy;

import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

  /** Requests to this path get a timeout much longer than the test. */
  private static final String LONG_TIMEOUT_PATH = "/long";

  /** Creating the filters of requests to this path takes longer than their timeout. */
  private static final String SLOW_FILTERS_PATH = "/slow-filters";

  /** The {@link HttpFilters#serverToProxyResponseTimedOut()} of requests to this path throws. */
  private static final String THROWING_TIMEOUT_CALLBACK_PATH = "/throwing-timeout-callback";

  /** Requests to this path are answered by the filters themselves, 200 OK. */
  private static final String SHORT_CIRCUIT_PATH = "/short-circuit";

  /** What the filters return from {@link HttpFilters#requestTimeout()}. */
  @Nullable private volatile Duration requestTimeout = REQUEST_TIMEOUT;

  private final AtomicInteger responseTimedOutCalls = new AtomicInteger();

  /** Runs in {@link HttpFilters#serverToProxyResponseTimedOut()}, on the client's event loop. */
  private volatile Runnable onResponseTimedOut = () -> {};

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

  /**
   * The upload of a buffered request took up all its time. The proxy must answer 504 before the
   * filters see the request: here they would answer it themselves, and that answer would complete
   * the request before a timer could fire.
   */
  @Test
  void answersExpiredBufferedRequestBeforeFilters() throws IOException {
    HttpProxyServer bufferingProxy =
        DefaultHttpProxyServer.bootstrap()
            .withPort(0)
            .withIdleConnectionTimeout(IDLE_TIMEOUT_SECONDS)
            .withFiltersSource(new RequestTimeoutFilters(1024))
            .start();
    try (Socket client = new Socket(UPSTREAM_HOST, bufferingProxy.getListenAddress().getPort())) {
      client.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
      write(
          client.getOutputStream(),
          requestHead("POST", SHORT_CIRCUIT_PATH) + "Content-Length: 10\r\n\r\n01234");
      sleep(REQUEST_TIMEOUT.toMillis() * 2);

      assertThat(sendAndReadHead(client, "56789")).startsWith("HTTP/1.1 504 Gateway Timeout\r\n");
      assertThat(responseTimedOutCalls).hasValue(1);
      assertClosedByProxy(client);
    } finally {
      bufferingProxy.abort();
    }
  }

  /**
   * A filter throws while the proxy answers a timed-out request. The timer swallows the exception,
   * so the proxy must close the client itself, not leave it open until its idle timeout.
   */
  @Test
  void closesClientWhenTimeoutCallbackThrows() throws IOException {
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      write(client.getOutputStream(), get(THROWING_TIMEOUT_CALLBACK_PATH));
      assertThat(readUntilClosed(client)).isEmpty();
      assertThat(responseTimedOutCalls).hasValue(1);
    }
  }

  /**
   * Creating the filters of an unbuffered request took up all its time. The time counts from the
   * request head, so the proxy answers 504 right away instead of forwarding the request: here the
   * server would answer it at once.
   */
  @Test
  void countsFilterCreationTime() throws IOException {
    AtomicBoolean serverGotRequest = new AtomicBoolean();
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          serverGotRequest.set(true);
          write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadHead(client, get(SLOW_FILTERS_PATH)))
          .startsWith("HTTP/1.1 504 Gateway Timeout\r\n");
      assertClosedByProxy(client);
      assertThat(serverGotRequest).isFalse();
    }
  }

  /**
   * The second of two pipelined requests times out first, while neither has been answered: a 504
   * would be taken for the response to the first one, so the proxy just closes.
   */
  @Test
  void closesInsteadOfAnsweringLaterPipelinedRequestFirst() throws IOException {
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          readHeaders(in);
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      write(client.getOutputStream(), get(LONG_TIMEOUT_PATH) + get());
      assertThat(readUntilClosed(client)).isEmpty();
      assertThat(responseTimedOutCalls).hasValue(0);
    }
  }

  /**
   * A pipelined request times out while the response to the request before it is still on its way:
   * a 504 would land in the middle of that response, so the proxy just closes.
   */
  @Test
  void closesInsteadOfAnsweringInTheMiddleOfAnEarlierResponse() throws IOException {
    CountDownLatch firstResponseStarted = new CountDownLatch(1);
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          // only 10 of the 100 announced body bytes
          write(out, "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n0123456789");
          firstResponseStarted.countDown();
          readHeaders(in);
          awaitTestEnd();
        });

    try (Socket client = connectToProxy()) {
      assertThat(sendAndReadHead(client, get(LONG_TIMEOUT_PATH))).startsWith("HTTP/1.1 200 OK\r\n");
      write(client.getOutputStream(), get());

      assertThat(readUntilClosed(client)).isEqualTo("0123456789");
      assertThat(responseTimedOutCalls).hasValue(0);
    }
  }

  /**
   * Closing the client doesn't close a pooled server connection: the timed-out request's connection
   * must be closed explicitly, or it stays borrowed and, with one connection per host, the next
   * request to the host gets 502.
   */
  @Test
  void releasesPooledConnectionOfTimedOutRequest() throws IOException, InterruptedException {
    HttpProxyServer pooledProxy =
        DefaultHttpProxyServer.bootstrap()
            .withPort(0)
            .withIdleConnectionTimeout(IDLE_TIMEOUT_SECONDS)
            .withSharedServerConnectionPool(true)
            .withMaxConnectionsPerHost(1)
            .withFiltersSource(new RequestTimeoutFilters(0))
            .start();
    try {
      serveConnectionsInOrder(
          (in, out) -> {
            readHeaders(in);
            awaitTestEnd();
          },
          (in, out) -> {
            readHeaders(in);
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            awaitTestEnd();
          });

      try (Socket client = new Socket(UPSTREAM_HOST, pooledProxy.getListenAddress().getPort())) {
        client.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
        assertThat(sendAndReadHead(client, get())).startsWith("HTTP/1.1 504 Gateway Timeout\r\n");
        assertClosedByProxy(client);
      }
      TestUtils.awaitEmptyConnectionPool(pooledProxy);
      try (Socket client = new Socket(UPSTREAM_HOST, pooledProxy.getListenAddress().getPort())) {
        client.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
        assertThat(sendAndReadHead(client, get())).startsWith("HTTP/1.1 200 OK\r\n");
        assertThat(readBody(client, 2)).isEqualTo("ok");
      }
    } finally {
      pooledProxy.abort();
    }
  }

  /**
   * The request times out while its pooled connection is still connecting: here a SOCKS5 chained
   * proxy accepts the connection but never answers. The connection must be closed, not left
   * borrowed until the connect or idle timeout, and the connection flow must not fall back to the
   * next chained proxy (a direct connection) and forward the abandoned request after all.
   */
  @Test
  void closesPooledConnectionStillConnectingForTimedOutRequest() throws Exception {
    AtomicBoolean serverGotRequest = new AtomicBoolean();
    serveOneConnection(
        (in, out) -> {
          readHeaders(in);
          serverGotRequest.set(true);
          write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
          awaitTestEnd();
        });
    try (ServerSocket socksProxy = new ServerSocket(0, 50, InetAddress.getByName(UPSTREAM_HOST))) {
      // fails the test instead of hanging if the proxy never connects
      socksProxy.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
      ChainedProxy stalledSocksProxy =
          new ChainedProxyAdapter() {
            @Override
            public InetSocketAddress getChainedProxyAddress() {
              return new InetSocketAddress(UPSTREAM_HOST, socksProxy.getLocalPort());
            }

            @Override
            public ChainedProxyType getChainedProxyType() {
              return ChainedProxyType.SOCKS5;
            }
          };
      HttpProxyServer pooledProxy =
          DefaultHttpProxyServer.bootstrap()
              .withPort(0)
              .withIdleConnectionTimeout(IDLE_TIMEOUT_SECONDS)
              .withConnectTimeout(IDLE_TIMEOUT_SECONDS * 1000)
              .withSharedServerConnectionPool(true)
              .withMaxConnectionsPerHost(1)
              .withChainProxyManager(
                  (request, chainedProxies, clientDetails) -> {
                    chainedProxies.add(stalledSocksProxy);
                    chainedProxies.add(ChainedProxyAdapter.FALLBACK_TO_DIRECT_CONNECTION);
                  })
              .withFiltersSource(new RequestTimeoutFilters(0))
              .start();
      try (Socket client = new Socket(UPSTREAM_HOST, pooledProxy.getListenAddress().getPort())) {
        client.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
        write(client.getOutputStream(), get());
        try (Socket socksConnection = socksProxy.accept()) {
          socksConnection.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);

          assertThat(readHead(client)).startsWith("HTTP/1.1 504 Gateway Timeout\r\n");
          assertClosedByProxy(client);
          assertClosedByProxy(socksConnection);
        }
        TestUtils.awaitEmptyConnectionPool(pooledProxy);
        assertThat(serverGotRequest).isFalse();
      } finally {
        pooledProxy.abort();
      }
    }
  }

  /**
   * A pooled connection may finish its setup while the timeout callback of its request runs: it
   * must not forward the request the client is about to get a 504 for. A POST could run twice if
   * the client retries it.
   */
  @Test
  void doesNotForwardRequestWhoseConnectionCompletesDuringTimeoutCallback() throws Exception {
    CountDownLatch timeoutCallbackStarted = new CountDownLatch(1);
    CountDownLatch requestForwarded = new CountDownLatch(1);
    onResponseTimedOut =
        () -> {
          timeoutCallbackStarted.countDown();
          try {
            // gives the server's event loop time to finish the setup and forward the request
            requestForwarded.await(1, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    try (ServerSocket socksProxy = new ServerSocket(0, 50, InetAddress.getByName(UPSTREAM_HOST))) {
      socksProxy.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
      HttpProxyServer pooledProxy = startPooledProxyChainedTo(socksProxy);
      try (Socket client = new Socket(UPSTREAM_HOST, pooledProxy.getListenAddress().getPort())) {
        client.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
        write(client.getOutputStream(), get());
        try (Socket socksConnection = socksProxy.accept()) {
          socksConnection.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
          assertThat(
                  timeoutCallbackStarted.await(CLIENT_READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
              .isTrue();
          completeSocks5Handshake(socksConnection);
          // the request, if forwarded, or the end of the stream once the connection is closed
          int firstByte = socksConnection.getInputStream().read();
          if (firstByte >= 0) {
            requestForwarded.countDown();
          }

          assertThat(firstByte).as("the timed-out request must not be forwarded").isEqualTo(-1);
          assertThat(readHead(client)).startsWith("HTTP/1.1 504 Gateway Timeout\r\n");
          assertClosedByProxy(client);
        }
        TestUtils.awaitEmptyConnectionPool(pooledProxy);
      } finally {
        pooledProxy.abort();
      }
    }
  }

  /** A proxy with a shared pool, which connects to the upstream through the given SOCKS5 proxy. */
  private HttpProxyServer startPooledProxyChainedTo(ServerSocket socksProxy) {
    ChainedProxy chainedSocksProxy =
        new ChainedProxyAdapter() {
          @Override
          public InetSocketAddress getChainedProxyAddress() {
            return new InetSocketAddress(UPSTREAM_HOST, socksProxy.getLocalPort());
          }

          @Override
          public ChainedProxyType getChainedProxyType() {
            return ChainedProxyType.SOCKS5;
          }
        };
    return DefaultHttpProxyServer.bootstrap()
        .withPort(0)
        .withIdleConnectionTimeout(IDLE_TIMEOUT_SECONDS)
        .withConnectTimeout(IDLE_TIMEOUT_SECONDS * 1000)
        .withSharedServerConnectionPool(true)
        .withMaxConnectionsPerHost(1)
        .withChainProxyManager(
            (request, chainedProxies, clientDetails) -> chainedProxies.add(chainedSocksProxy))
        .withFiltersSource(new RequestTimeoutFilters(0))
        .start();
  }

  /** Answers a SOCKS5 greeting without authentication and a CONNECT command with success. */
  private static void completeSocks5Handshake(Socket socksConnection) throws IOException {
    DataInputStream in = new DataInputStream(socksConnection.getInputStream());
    OutputStream out = socksConnection.getOutputStream();
    in.readUnsignedByte(); // version
    in.readFully(new byte[in.readUnsignedByte()]); // authentication methods
    out.write(new byte[] {5, 0});
    out.flush();
    in.readFully(new byte[3]); // version, command, reserved
    int addressType = in.readUnsignedByte();
    int addressLength =
        addressType == 1 ? 4 : addressType == 4 ? 16 : in.readUnsignedByte(); // IPv4, IPv6, domain
    in.readFully(new byte[addressLength + 2]); // address and port
    out.write(new byte[] {5, 0, 0, 1, 0, 0, 0, 0, 0, 0});
    out.flush();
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
      if (originalRequest.uri().endsWith(SLOW_FILTERS_PATH)) {
        sleep(REQUEST_TIMEOUT.toMillis() * 2);
      }
      return new HttpFiltersAdapter(originalRequest, ctx) {
        @Override
        public @Nullable Duration requestTimeout() {
          return originalRequest.uri().endsWith(LONG_TIMEOUT_PATH)
              ? Duration.ofMinutes(1)
              : requestTimeout;
        }

        @Override
        public @Nullable HttpResponse clientToProxyRequest(HttpObject httpObject) {
          if (originalRequest.uri().endsWith(SHORT_CIRCUIT_PATH)) {
            return new DefaultFullHttpResponse(HTTP_1_1, OK);
          }
          return null;
        }

        @Override
        public void serverToProxyResponseTimedOut() {
          responseTimedOutCalls.incrementAndGet();
          onResponseTimedOut.run();
          if (originalRequest.uri().endsWith(THROWING_TIMEOUT_CALLBACK_PATH)) {
            throw new IllegalStateException("filter failure in serverToProxyResponseTimedOut");
          }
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

  /**
   * Accepts one connection per behaviour, in order, and runs each behaviour on its own connection.
   */
  private void serveConnectionsInOrder(Upstream... behaviours) {
    Thread acceptor =
        new Thread(
            () -> {
              for (Upstream behaviour : behaviours) {
                Socket socket;
                try {
                  socket = upstream.accept();
                } catch (IOException e) {
                  return;
                }
                Thread handler =
                    new Thread(
                        () -> {
                          try (Socket s = socket) {
                            behaviour.serve(s.getInputStream(), s.getOutputStream());
                          } catch (IOException | InterruptedException ignored) {
                            // the test fails on the client side
                          }
                        },
                        "upstream");
                handler.setDaemon(true);
                handler.start();
              }
            },
            "upstream-acceptor");
    acceptor.setDaemon(true);
    acceptor.start();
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
    return get("/");
  }

  private String get(String path) {
    return requestHead("GET", path) + "\r\n";
  }

  /** The request line and Host header of a request to the upstream, without the closing CRLF. */
  private String requestHead(String method) {
    return requestHead(method, "/");
  }

  private String requestHead(String method, String path) {
    String target = UPSTREAM_HOST + ":" + upstream.getLocalPort();
    return method + " http://" + target + path + " HTTP/1.1\r\nHost: " + target + "\r\n";
  }

  /** Everything the proxy sends until it closes the connection. */
  private static String readUntilClosed(Socket client) throws IOException {
    try {
      return new String(client.getInputStream().readAllBytes(), US_ASCII);
    } catch (SocketTimeoutException e) {
      throw new AssertionError(
          "the proxy did not close the client connection within "
              + CLIENT_READ_TIMEOUT_MILLIS
              + " ms",
          e);
    }
  }

  /** Sends {@code data} to the proxy and returns the head of the next response, body unread. */
  private static String sendAndReadHead(Socket client, String data) throws IOException {
    write(client.getOutputStream(), data);
    return readHead(client);
  }

  /** Reads the head of the next response, body unread. */
  private static String readHead(Socket client) throws IOException {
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
