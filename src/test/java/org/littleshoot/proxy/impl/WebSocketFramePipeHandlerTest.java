package org.littleshoot.proxy.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.Test;

class WebSocketFramePipeHandlerTest {
  private static final int LIMIT = 10;

  private final ProxyConnection<?> sink = mock();
  private final EmbeddedChannel sinkChannel = new EmbeddedChannel();
  private final Promise<Void> sinkReady = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
  private final EmbeddedChannel origin =
      new EmbeddedChannel(new WebSocketFramePipeHandler(sink, null, false, sinkReady, null, LIMIT));

  {
    sink.channel = sinkChannel;
    when(sink.getCurrentState()).thenReturn(ConnectionState.AWAITING_CHUNK);
  }

  @Test
  void holdsFramesUntilTheSinkIsReadyThenForwardsThemInOrder() {
    origin.writeInbound(bytes("one"), bytes("two"));
    assertThat(sinkChannel.<ByteBuf>readOutbound()).isNull();

    sinkReady.setSuccess(null);
    origin.runPendingTasks();

    assertThat(text(sinkChannel.readOutbound())).isEqualTo("one");
    assertThat(text(sinkChannel.readOutbound())).isEqualTo("two");
  }

  @Test
  void abortsTheUpgradeWhenMoreThanTheLimitIsHeld() {
    final ByteBuf first = bytes("123456");
    final ByteBuf second = bytes("789012");

    origin.writeInbound(first);
    origin.writeInbound(second);

    assertThat(first.refCnt()).as("held frame released").isZero();
    assertThat(second.refCnt()).as("overflowing frame released").isZero();
    assertThat(origin.isActive()).as("origin closed").isFalse();
    verify(sink).disconnect();
  }

  @Test
  void forwardsNothingWhenTheSinkBecomesReadyAfterTheAbort() {
    origin.writeInbound(bytes("1234567890123"));

    sinkReady.setSuccess(null);
    origin.runPendingTasks();

    assertThat(sinkChannel.<ByteBuf>readOutbound()).isNull();
  }

  @Test
  void holdsUpToTheLimitWithoutAborting() {
    final ByteBuf exactlyTheLimit = bytes("0123456789");

    origin.writeInbound(exactlyTheLimit);

    assertThat(origin.isActive()).isTrue();
    verify(sink, never()).disconnect();
    assertThat(exactlyTheLimit.refCnt()).isEqualTo(1);
  }

  private static ByteBuf bytes(final String text) {
    return Unpooled.copiedBuffer(text, java.nio.charset.StandardCharsets.US_ASCII);
  }

  private static String text(final ByteBuf buf) {
    final String text = buf.toString(java.nio.charset.StandardCharsets.US_ASCII);
    buf.release();
    return text;
  }
}
