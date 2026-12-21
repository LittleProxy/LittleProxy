package org.littleshoot.proxy.impl;

import static java.util.Objects.requireNonNull;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpContent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import java.util.ArrayDeque;
import java.util.function.Supplier;
import org.littleshoot.proxy.HttpFilters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link ChannelInboundHandlerAdapter} that forwards raw WebSocket frame bytes to the peer
 * connection and optionally notifies an {@link HttpFilters} observer via {@link
 * HttpFilters#webSocketFrameReceived(Supplier, boolean)}.
 *
 * <p>Installed on both the client-to-proxy and proxy-to-server channels after a WebSocket upgrade,
 * replacing the HTTP codec pipeline.
 */
public class WebSocketFramePipeHandler extends ChannelInboundHandlerAdapter {
  /** The default limit on the bytes held back while the sink finishes its upgrade response. */
  static final int DEFAULT_MAX_HELD_BYTES = 1024 * 1024;

  private static final Logger log = LoggerFactory.getLogger(WebSocketFramePipeHandler.class);
  private final ProxyConnection<?> sink;
  private final HttpFilters filters;
  private final boolean fromClient;

  /**
   * Completes once the sink may be written to as a raw pipe, or null if it always may. Until then,
   * what arrives is held back, in order. Only touched on this handler's event loop.
   */
  private final Future<?> sinkReady;

  /** The most this handler holds back while waiting for {@link #sinkReady}. */
  private final int maxHeldBytes;

  /** Runs when this channel closes, in place of the connection handler this one replaced. */
  private final Runnable onChannelInactive;

  private final ArrayDeque<Object> held = new ArrayDeque<>();
  private int heldBytes;
  private boolean sinkIsReady;
  private boolean sinkFailed;

  /** This channel closed while frames were still held: finish closing once they are settled. */
  private boolean closedWhileHeld;

  public WebSocketFramePipeHandler(
      final ProxyConnection<?> sink, final HttpFilters filters, final boolean fromClient) {
    this(sink, filters, fromClient, null, null, DEFAULT_MAX_HELD_BYTES);
  }

  /**
   * @param sinkReady completes when the sink has finished its own HTTP upgrade response and can
   *     carry raw bytes. Until then bytes read here are held, so they cannot overtake that response
   *     or run into the HTTP encoder that is still writing it. If it fails, they are dropped.
   * @param onChannelInactive run when this channel closes, before the sink is disconnected; used to
   *     keep the cleanup of the connection handler this one replaced. May be null.
   */
  public WebSocketFramePipeHandler(
      final ProxyConnection<?> sink,
      final HttpFilters filters,
      final boolean fromClient,
      final Future<?> sinkReady,
      final Runnable onChannelInactive) {
    this(sink, filters, fromClient, sinkReady, onChannelInactive, DEFAULT_MAX_HELD_BYTES);
  }

  /**
   * @param maxHeldBytes the most to hold back while waiting for {@code sinkReady}. A peer that
   *     sends more than that before the sink is ready has the upgrade aborted: what is held is
   *     released and both connections are closed.
   */
  WebSocketFramePipeHandler(
      final ProxyConnection<?> sink,
      final HttpFilters filters,
      final boolean fromClient,
      final Future<?> sinkReady,
      final Runnable onChannelInactive,
      final int maxHeldBytes) {
    this.maxHeldBytes = maxHeldBytes;
    this.sink = requireNonNull(sink, "sink cannot be null");
    this.filters = filters;
    this.fromClient = fromClient;
    this.sinkReady = sinkReady;
    this.onChannelInactive = onChannelInactive;
    this.sinkIsReady = sinkReady == null;
  }

  @Override
  public void handlerAdded(final ChannelHandlerContext ctx) {
    if (sinkReady != null) {
      sinkReady.addListener(
          done -> ctx.executor().execute(() -> sinkSettled(ctx, done.isSuccess())));
    }
  }

  @Override
  public void handlerRemoved(final ChannelHandlerContext ctx) {
    // Netty removes the handlers of a closed channel. What is held when the origin closed is
    // still owed to the client, so sinkSettled() decides what becomes of it.
    if (!closedWhileHeld) {
      releaseHeld();
    }
  }

  private void sinkSettled(final ChannelHandlerContext ctx, final boolean success) {
    if (sinkFailed) {
      return; // the upgrade was aborted already
    }
    sinkIsReady = true;
    sinkFailed = !success;
    if (success) {
      heldBytes = 0;
      for (Object msg = held.poll(); msg != null; msg = held.poll()) {
        forward(msg);
      }
    } else {
      releaseHeld();
    }
    if (closedWhileHeld) {
      closedWhileHeld = false;
      channelClosed();
    }
  }

  private void releaseHeld() {
    heldBytes = 0;
    for (Object msg = held.poll(); msg != null; msg = held.poll()) {
      ReferenceCountUtil.release(msg);
    }
  }

  @Override
  public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
    if (sinkReady != null && msg instanceof HttpContent) {
      // The empty last chunk that follows the 101 response: nothing for a raw pipe to carry.
      ReferenceCountUtil.release(msg);
      return;
    }
    if (sinkFailed) {
      ReferenceCountUtil.release(msg);
    } else if (sinkIsReady) {
      forward(msg);
    } else {
      hold(ctx, msg);
    }
  }

  private void hold(final ChannelHandlerContext ctx, final Object msg) {
    final int size = msg instanceof ByteBuf ? ((ByteBuf) msg).readableBytes() : 0;
    if (heldBytes + size > maxHeldBytes) {
      log.warn(
          "Aborting the WebSocket upgrade: more than {} bytes received before the peer was ready",
          maxHeldBytes);
      ReferenceCountUtil.release(msg);
      // terminal: later input is discarded, and closing this channel disconnects the sink
      sinkFailed = true;
      sinkIsReady = true;
      releaseHeld();
      ctx.close();
      return;
    }
    heldBytes += size;
    held.add(msg);
  }

  private void forward(final Object msg) {
    if (filters != null && msg instanceof ByteBuf) {
      try {
        filters.webSocketFrameReceived(new WebSocketFrameBytes((ByteBuf) msg), fromClient);
      } catch (Exception e) {
        log.error("Failed to notify listeners that websocket frame received", e);
      }
    }
    Channel channel = sink.channel;
    if (channel != null) {
      channel.writeAndFlush(msg);
    }
  }

  @Override
  public void channelInactive(final ChannelHandlerContext ctx) {
    if (!sinkIsReady) {
      // The origin may have sent a last frame and closed. Disconnecting the sink now would lose
      // what is held, so close once the sink has settled and the frames have been forwarded.
      closedWhileHeld = true;
      return;
    }
    channelClosed();
  }

  private void channelClosed() {
    releaseHeld();
    if (onChannelInactive != null) {
      try {
        onChannelInactive.run();
      } catch (Exception e) {
        log.error("Failed to clean up after the connection closed", e);
      }
    }
    if (!sink.getCurrentState().isDisconnectingOrDisconnected()) {
      sink.disconnect();
    }
  }

  private static class WebSocketFrameBytes implements Supplier<byte[]> {
    private final ByteBuf message;

    private WebSocketFrameBytes(ByteBuf message) {
      this.message = message;
    }

    @Override
    public byte[] get() {
      byte[] frameBytes = new byte[message.readableBytes()];
      message.getBytes(message.readerIndex(), frameBytes);
      return frameBytes;
    }
  }
}
