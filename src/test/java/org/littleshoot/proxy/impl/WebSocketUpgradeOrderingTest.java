package org.littleshoot.proxy.impl;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.littleshoot.proxy.ActivityTrackerAdapter;
import org.littleshoot.proxy.FlowContext;
import org.littleshoot.proxy.HttpProxyServer;

/**
 * Deterministic check that the client side of a WebSocket upgrade stops parsing HTTP
 * <em>before</em> the 101 Switching Protocols response is written, not after.
 *
 * <p>A client may send its first frame as soon as it sees the 101. {@link
 * ClientToProxyConnection#upgradeCleanupGate} holds the proxy in the state where the 101 is written
 * but its follow-up work has not run, so the frame is guaranteed to arrive in that window. If the
 * HTTP decoder were still installed then, it would answer the frame with 400 Bad Request.
 */
@Isolated // the hook is static
final class WebSocketUpgradeOrderingTest {
  /** A masked text frame, as a client sends it: "Hello" with the mask 0a0a0a0a. */
  private static final byte[] FRAME = {
    (byte) 0x81, (byte) 0x85, 0x0a, 0x0a, 0x0a, 0x0a, 0x42, 0x6f, 0x66, 0x66, 0x65
  };

  private final ExecutorService originThreads = Executors.newCachedThreadPool();
  private final CompletableFuture<byte[]> frameReceivedByOrigin = new CompletableFuture<>();
  private final CompletableFuture<Void> cleanupGate = new CompletableFuture<>();
  private final CompletableFuture<Void> originSentFrame = new CompletableFuture<>();
  private final CompletableFuture<Void> clientDisconnected = new CompletableFuture<>();
  private HttpProxyServer proxy;
  private ServerSocket origin;

  @AfterEach
  void tearDown() throws IOException {
    releaseCleanup();
    ClientToProxyConnection.upgradeCleanupGate = null;
    if (proxy != null) {
      proxy.abort();
    }
    if (origin != null) {
      origin.close();
    }
    originThreads.shutdownNow();
  }

  @Test
  @Timeout(20)
  void firstFrameIsForwardedWhileTheUpgradeFollowUpIsStillPending() throws Exception {
    ClientToProxyConnection.upgradeCleanupGate = cleanupGate;
    startOriginAndProxy(false);

    try (Socket socket = connectToProxy()) {
      final OutputStream out = socket.getOutputStream();
      sendUpgradeRequest(out);
      assertThat(readUntilEndOfHeaders(socket.getInputStream())).startsWith("HTTP/1.1 101");

      out.write(FRAME);
      out.flush();

      // the cleanup is still held, so this is the window the frame had to get through
      assertThat(frameReceivedByOrigin.get(10, TimeUnit.SECONDS)).isEqualTo(FRAME);
      assertThat(cleanupGate).isNotDone();
    }
  }

  /**
   * The origin may send a frame right after its 101, and even close right after it. The frame must
   * reach the client after the proxy's own 101, and not run into the HTTP encoder that is still
   * writing that response; and closing the origin must not lose it.
   */
  @Test
  @Timeout(20)
  void frameSentByTheOriginRightAfterTheUpgradeWaitsForTheUpgradeResponseToBeWritten()
      throws Exception {
    ClientToProxyConnection.upgradeCleanupGate = cleanupGate;
    startOriginAndProxy(true);

    try (Socket socket = connectToProxy()) {
      sendUpgradeRequest(socket.getOutputStream());
      final InputStream in = socket.getInputStream();
      assertThat(readUntilEndOfHeaders(in)).startsWith("HTTP/1.1 101");

      // the origin has sent its frame and closed; give the proxy time to process both
      originSentFrame.get(10, TimeUnit.SECONDS);
      socket.setSoTimeout(500);
      assertThatThrownBy(() -> in.readNBytes(FRAME.length))
          .isInstanceOf(SocketTimeoutException.class);

      socket.setSoTimeout(10000);
      releaseCleanup();
      assertThat(in.readNBytes(FRAME.length)).isEqualTo(FRAME);
      assertThat(in.read()).as("end of stream once the origin has gone").isEqualTo(-1);
    }
  }

  /** The client-side cleanup must still run when the client leaves while the cleanup is pending. */
  @Test
  @Timeout(20)
  void clientDisconnectIsReportedWhenTheClientLeavesBeforeTheUpgradeCleanupRuns() throws Exception {
    ClientToProxyConnection.upgradeCleanupGate = cleanupGate;
    startOriginAndProxy(true);

    try (Socket socket = connectToProxy()) {
      sendUpgradeRequest(socket.getOutputStream());
      assertThat(readUntilEndOfHeaders(socket.getInputStream())).startsWith("HTTP/1.1 101");
    }

    clientDisconnected.get(10, TimeUnit.SECONDS);
  }

  private void startOriginAndProxy(final boolean originSendsFrameRightAfterUpgrade)
      throws IOException {
    origin = new ServerSocket(0);
    originThreads.submit(() -> serveOnce(originSendsFrameRightAfterUpgrade));
    proxy =
        DefaultHttpProxyServer.bootstrap()
            .withPort(0)
            .plusActivityTracker(
                new ActivityTrackerAdapter() {
                  @Override
                  public void clientDisconnected(
                      final FlowContext flowContext, final SSLSession sslSession) {
                    clientDisconnected.complete(null);
                  }
                })
            .start();
  }

  private void releaseCleanup() {
    cleanupGate.complete(null);
  }

  private Socket connectToProxy() throws IOException {
    final Socket socket =
        new Socket(proxy.getListenAddress().getHostString(), proxy.getListenAddress().getPort());
    socket.setSoTimeout(10000);
    return socket;
  }

  private void sendUpgradeRequest(final OutputStream out) throws IOException {
    final String target = "127.0.0.1:" + origin.getLocalPort();
    out.write(
        ("GET http://"
                + target
                + "/websocket HTTP/1.1\r\n"
                + "Host: "
                + target
                + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "\r\n")
            .getBytes(US_ASCII));
    out.flush();
  }

  /**
   * Completes the WebSocket handshake, optionally sends a frame straight after it, then records the
   * first frame it receives.
   */
  private void serveOnce(final boolean sendFrameRightAfterUpgrade) {
    try (Socket socket = origin.accept()) {
      socket.setSoTimeout(10000);
      final InputStream in = socket.getInputStream();
      final OutputStream out = socket.getOutputStream();
      readUntilEndOfHeaders(in);
      out.write(
          ("HTTP/1.1 101 Switching Protocols\r\n"
                  + "Upgrade: websocket\r\n"
                  + "Connection: Upgrade\r\n"
                  + "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n"
                  + "\r\n")
              .getBytes(US_ASCII));
      out.flush();
      if (sendFrameRightAfterUpgrade) {
        out.write(FRAME);
        out.flush();
        originSentFrame.complete(null);
        // and close, as an origin that has nothing more to say may
      } else {
        frameReceivedByOrigin.complete(in.readNBytes(FRAME.length));
      }
    } catch (IOException e) {
      frameReceivedByOrigin.completeExceptionally(e);
    }
  }

  private static String readUntilEndOfHeaders(final InputStream in) throws IOException {
    final ByteArrayOutputStream headers = new ByteArrayOutputStream();
    while (!headers.toString(US_ASCII).endsWith("\r\n\r\n")) {
      final int b = in.read();
      if (b < 0) {
        break;
      }
      headers.write(b);
    }
    return headers.toString(US_ASCII);
  }
}
