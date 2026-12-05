package org.littleshoot.proxy;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Jetty handler that fully reads the request body before responding with 200 OK.
 *
 * <p>Reading the whole body matters for tests that send a request body through the proxy: a server
 * that responds without consuming the body (e.g. a bare Jetty {@code Server} returning 404) may
 * close the connection while the proxy is still forwarding the last chunks, which makes callbacks
 * like {@link HttpFilters#proxyToServerRequestSent()} flaky.
 *
 * <p>If the request URI contains "hang", the handler sleeps for 90 seconds before responding.
 */
final class ReadRequestBodyHandler extends Handler.Abstract {
  private static final Logger log = LoggerFactory.getLogger(ReadRequestBodyHandler.class);

  private final byte @Nullable [] content;

  /**
   * @param content the response body; if null, the body is "Received N bytes\n", where N is the
   *     number of request body bytes read
   */
  ReadRequestBodyHandler(byte @Nullable [] content) {
    this.content = content;
  }

  @Override
  public boolean handle(Request request, Response response, Callback callback) throws IOException {
    if (request.getHttpURI().getPath().contains("hang")) {
      log.info("Hanging as requested");
      try {
        Thread.sleep(90000);
      } catch (InterruptedException ie) {
        log.info("Stopped hanging due to interruption");
      }
    }

    long numberOfBytesRead = 0;
    try (InputStream in = new BufferedInputStream(Content.Source.asInputStream(request))) {
      while (in.read() != -1) {
        numberOfBytesRead += 1;
      }
    }
    log.debug("Done reading # of bytes: {}", numberOfBytesRead);

    byte[] body =
        content != null ? content : ("Received " + numberOfBytesRead + " bytes\n").getBytes(UTF_8);
    response.setStatus(HttpStatus.OK_200);
    response.getHeaders().put(HttpHeader.CONTENT_LENGTH, body.length);
    response.write(true, ByteBuffer.wrap(body), callback);
    return true;
  }
}
