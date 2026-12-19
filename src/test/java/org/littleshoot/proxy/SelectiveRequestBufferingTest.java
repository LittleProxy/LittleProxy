package org.littleshoot.proxy;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.littleshoot.proxy.TestUtils.createProxiedHttpClient;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.GZIPOutputStream;
import org.apache.http.HttpHost;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;
import org.eclipse.jetty.server.Server;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;

/**
 * Tests {@link HttpFiltersSource#shouldBufferRequest(HttpRequest)}: only selected requests are
 * buffered (and can be short-circuited based on their content), while all other requests on the
 * same client connection are streamed through unmodified and without size limit.
 */
public final class SelectiveRequestBufferingTest {
  private static final int MAX_BUFFER_SIZE = 10_000;
  private static final String BUFFERED_PATH = "/buffered";

  private final Server webServer = TestUtils.startWebServer();
  private final int webServerPort = TestUtils.findLocalHttpPort(webServer);

  /** Type of the first {@link HttpObject} each filter saw, per request. */
  private final List<String> filteredRequestTypes = new CopyOnWriteArrayList<>();

  private final Set<Channel> clientChannels = ConcurrentHashMap.newKeySet();

  private final HttpProxyServer proxyServer =
      DefaultHttpProxyServer.bootstrap()
          .withPort(0)
          .withFiltersSource(
              new HttpFiltersSourceAdapter() {
                @Override
                public int getMaximumRequestBufferSizeInBytes() {
                  return MAX_BUFFER_SIZE;
                }

                @Override
                public boolean shouldBufferRequest(@NonNull HttpRequest request) {
                  return request.uri().endsWith(BUFFERED_PATH);
                }

                @Override
                public HttpFilters filterRequest(
                    @NonNull HttpRequest originalRequest, @NonNull ChannelHandlerContext ctx) {
                  clientChannels.add(ctx.channel());
                  return new ShortCircuitBufferedRequests(originalRequest, ctx);
                }
              })
          .start();

  private final CloseableHttpClient httpClient =
      createProxiedHttpClient(proxyServer.getListenAddress().getPort());

  @AfterEach
  void tearDown() throws Exception {
    try {
      httpClient.close();
      proxyServer.abort();
    } finally {
      webServer.stop();
    }
  }

  @Test
  void buffersOnlySelectedRequests_andStreamsOthersOnTheSameConnection() throws Exception {
    // larger than the buffer size: would fail with 413 if it was buffered
    assertThat(post("/", new byte[20_000], null)).isEqualTo("Received 20000 bytes\n");
    assertThat(post(BUFFERED_PATH, "hello".getBytes(UTF_8), null))
        .isEqualTo("short-circuited: hello");

    // not buffered, so not decompressed either: the server receives the original gzipped bytes
    byte[] gzipped = gzip("x".repeat(5_000));
    assertThat(post("/", gzipped, "gzip")).isEqualTo("Received " + gzipped.length + " bytes\n");
    // buffered requests are decompressed before reaching the filter
    assertThat(post(BUFFERED_PATH, gzip("compressed hello"), "gzip"))
        .isEqualTo("short-circuited: compressed hello");

    assertThat(filteredRequestTypes).containsExactly("chunked", "full", "chunked", "full");
    assertThat(clientChannels).as("all requests share one client connection").hasSize(1);
  }

  @Test
  void selectedRequestLargerThanBufferSizeIsRejected() throws Exception {
    HttpPost request = newPost(BUFFERED_PATH, new byte[MAX_BUFFER_SIZE + 1], null);

    org.apache.http.HttpResponse response =
        httpClient.execute(new HttpHost("127.0.0.1", webServerPort), request);
    EntityUtils.consume(response.getEntity());

    assertThat(response.getStatusLine().getStatusCode()).isEqualTo(413);
    assertThat(filteredRequestTypes).isEmpty();
  }

  private String post(String path, byte[] body, @Nullable String contentEncoding)
      throws IOException {
    org.apache.http.HttpResponse response =
        httpClient.execute(
            new HttpHost("127.0.0.1", webServerPort), newPost(path, body, contentEncoding));
    assertThat(response.getStatusLine().getStatusCode()).isEqualTo(200);
    return EntityUtils.toString(response.getEntity(), UTF_8);
  }

  private static HttpPost newPost(String path, byte[] body, @Nullable String contentEncoding) {
    HttpPost request = new HttpPost(path);
    request.setConfig(TestUtils.REQUEST_TIMEOUT_CONFIG);
    ByteArrayEntity entity = new ByteArrayEntity(body);
    entity.setChunked(true);
    request.setEntity(entity);
    if (contentEncoding != null) {
      request.setHeader("Content-Encoding", contentEncoding);
    }
    return request;
  }

  private static byte[] gzip(String text) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
      out.write(text.getBytes(UTF_8));
    }
    return bytes.toByteArray();
  }

  /** Answers buffered requests itself, echoing their (decompressed) content. */
  private final class ShortCircuitBufferedRequests extends HttpFiltersAdapter {
    ShortCircuitBufferedRequests(HttpRequest originalRequest, ChannelHandlerContext ctx) {
      super(originalRequest, ctx);
    }

    @Override
    public @Nullable HttpResponse clientToProxyRequest(@NonNull HttpObject httpObject) {
      if (!(httpObject instanceof HttpRequest)) {
        return null;
      }
      if (!(httpObject instanceof FullHttpRequest)) {
        filteredRequestTypes.add("chunked");
        return null;
      }
      filteredRequestTypes.add("full");
      String content = ((FullHttpRequest) httpObject).content().toString(UTF_8);
      FullHttpResponse response =
          new DefaultFullHttpResponse(
              HttpVersion.HTTP_1_1,
              HttpResponseStatus.OK,
              Unpooled.copiedBuffer("short-circuited: " + content, UTF_8));
      response.headers().set(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes());
      return response;
    }
  }
}
