package org.littleshoot.proxy.impl;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.HttpFiltersSourceAdapter;

/** Unit tests for the handlers installed by {@link SelectiveRequestBuffering}. */
class SelectiveRequestBufferingHandlersTest {
  private static final int MAX_BUFFER_SIZE = 10;

  private final ReadCounter readCounter = new ReadCounter();
  private final EmbeddedChannel channel = newChannel(readCounter);

  private static EmbeddedChannel newChannel(ReadCounter readCounter) {
    EmbeddedChannel channel = new EmbeddedChannel(readCounter);
    SelectiveRequestBuffering.addTo(
        channel.pipeline(),
        new HttpFiltersSourceAdapter() {
          @Override
          public boolean shouldBufferRequest(@NonNull HttpRequest request) {
            return request.uri().equals("/buffered");
          }
        },
        MAX_BUFFER_SIZE);
    return channel;
  }

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
  }

  @Test
  void passingThroughUnbufferedContent_doesNotRequestReadsWhileReadingIsPaused() {
    channel.config().setAutoRead(false);
    readCounter.reads = 0; // ignore the read issued on channel activation

    channel.writeInbound(chunkedPost("/streamed"));
    channel.writeInbound(content("first chunk"));
    channel.writeInbound(content("second chunk"));
    channel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);

    assertThat(readCounter.reads).isZero();
    assertThat(channel.inboundMessages()).hasSize(4);
  }

  @Test
  void unbufferedRequestAfterOversizedBufferedRequest_keepsItsContent() {
    // a declared Content-Length over the limit is answered with 413 without closing the connection
    String tooLargeBody = "more than ten bytes";
    HttpRequest tooLarge =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/buffered");
    tooLarge.headers().set(HttpHeaderNames.CONTENT_LENGTH, tooLargeBody.length());
    channel.writeInbound(tooLarge);
    channel.writeInbound(new DefaultLastHttpContent(Unpooled.copiedBuffer(tooLargeBody, UTF_8)));

    FullHttpResponse response = channel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
    response.release();
    assertThat(channel.isOpen()).as("keep-alive connection stays open").isTrue();
    assertThat(channel.inboundMessages()).isEmpty();

    channel.writeInbound(chunkedPost("/streamed"));
    channel.writeInbound(content("streamed body"));
    channel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);

    HttpRequest request = channel.readInbound();
    assertThat(request.uri()).isEqualTo("/streamed");
    HttpContent body = channel.readInbound();
    assertThat(body.content().toString(UTF_8)).isEqualTo("streamed body");
    body.release();
    Object last = channel.readInbound();
    assertThat(last).isInstanceOf(LastHttpContent.class);
    ReferenceCountUtil.release(last);
  }

  private static HttpRequest chunkedPost(String uri) {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, uri);
    request.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
    return request;
  }

  private static HttpContent content(String text) {
    return new DefaultHttpContent(Unpooled.copiedBuffer(text, UTF_8));
  }

  private static final class ReadCounter extends ChannelOutboundHandlerAdapter {
    private int reads;

    @Override
    public void read(ChannelHandlerContext ctx) {
      reads++;
      ctx.read();
    }
  }
}
