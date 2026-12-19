package org.littleshoot.proxy.impl;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpContentDecompressor;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequest;
import org.jspecify.annotations.NullMarked;
import org.littleshoot.proxy.HttpFiltersSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-request decompression and aggregation of incoming requests on a client-to-proxy channel.
 *
 * <p>A single client connection can carry many requests (keep-alive), to many different hosts, so
 * whether to buffer is decided per request by {@link HttpFiltersSource#shouldBufferRequest}. The
 * decision is taken by the decompressor (the first of the two handlers to see each {@link
 * HttpRequest}) and shared with the aggregator, so that both handlers either process the whole
 * request (initial request and all its content) or let it pass through untouched.
 */
@NullMarked
final class SelectiveRequestBuffering {
  private static final Logger LOG = LoggerFactory.getLogger(SelectiveRequestBuffering.class);

  private final HttpFiltersSource filtersSource;

  /** Whether the request currently being read is buffered. Only accessed on the event loop. */
  private boolean bufferingCurrentRequest = true;

  /**
   * When the head of the request currently being read arrived, by {@link System#nanoTime()}. A
   * buffered request reaches {@link ClientToProxyConnection} only once its whole body has been
   * received, and this is when that body started.
   */
  private volatile long currentRequestStartNanos = System.nanoTime();

  SelectiveRequestBuffering(HttpFiltersSource filtersSource) {
    this.filtersSource = filtersSource;
  }

  static SelectiveRequestBuffering addTo(
      ChannelPipeline pipeline, HttpFiltersSource filtersSource, int numberOfBytesToBuffer) {
    SelectiveRequestBuffering buffering = new SelectiveRequestBuffering(filtersSource);
    pipeline.addLast("inflater", buffering.new Decompressor());
    pipeline.addLast("aggregator", buffering.new Aggregator(numberOfBytesToBuffer));
    return buffering;
  }

  /**
   * When the head of the request most recently read arrived, by {@link System#nanoTime()}: before
   * its body, even if the request was buffered.
   */
  long currentRequestStartNanos() {
    return currentRequestStartNanos;
  }

  private boolean decide(HttpRequest request) {
    currentRequestStartNanos = System.nanoTime();
    try {
      bufferingCurrentRequest = filtersSource.shouldBufferRequest(request);
    } catch (RuntimeException e) {
      LOG.warn("shouldBufferRequest() failed for {}, buffering the request", request.uri(), e);
      bufferingCurrentRequest = true;
    }
    LOG.debug("Buffering request {}: {}", request.uri(), bufferingCurrentRequest);
    return bufferingCurrentRequest;
  }

  /** Decompresses only the requests that are buffered. */
  final class Decompressor extends HttpContentDecompressor {
    /** Whether a message was passed through untouched since the last read completion. */
    private boolean passedThroughSinceReadComplete;

    Decompressor() {
      super(false, 0);
    }

    @Override
    public boolean acceptInboundMessage(Object msg) throws Exception {
      boolean accept = accepts(msg);
      if (!accept) {
        passedThroughSinceReadComplete = true;
      }
      return accept;
    }

    private boolean accepts(Object msg) throws Exception {
      if (!super.acceptInboundMessage(msg)) {
        return false;
      }
      if (msg instanceof HttpRequest) {
        return decide((HttpRequest) msg);
      }
      return !(msg instanceof HttpContent) || bufferingCurrentRequest;
    }

    /**
     * {@link io.netty.handler.codec.http.HttpContentDecoder} requests another read on read
     * completion unless its {@code decode()} produced output, so that it doesn't stall when
     * compressed input yields nothing yet. Messages passed through don't go through {@code
     * decode()}, so without this override every batch of them would trigger a read even while the
     * proxy has paused reading from the client (backpressure, {@code autoRead == false}). When
     * something was passed through, downstream handlers received data and drive further reads
     * themselves.
     */
    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
      if (passedThroughSinceReadComplete) {
        passedThroughSinceReadComplete = false;
        ctx.fireChannelReadComplete();
      } else {
        super.channelReadComplete(ctx);
      }
    }
  }

  /**
   * Aggregates only the requests that are buffered. The content of an unbuffered request is
   * rejected explicitly rather than relying on {@link io.netty.handler.codec.MessageAggregator}
   * only accepting content while aggregating: after an oversized request was rejected with 413 on a
   * keep-alive connection, the aggregator still considers itself aggregating and would silently
   * discard the next request's content.
   */
  final class Aggregator extends HttpObjectAggregator {
    Aggregator(int maxContentLength) {
      super(maxContentLength);
    }

    @Override
    public boolean acceptInboundMessage(Object msg) throws Exception {
      if (!bufferingCurrentRequest) {
        return false;
      }
      return super.acceptInboundMessage(msg);
    }
  }
}
