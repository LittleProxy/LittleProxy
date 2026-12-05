package org.littleshoot.proxy.impl;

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

  SelectiveRequestBuffering(HttpFiltersSource filtersSource) {
    this.filtersSource = filtersSource;
  }

  static void addTo(
      ChannelPipeline pipeline, HttpFiltersSource filtersSource, int numberOfBytesToBuffer) {
    SelectiveRequestBuffering buffering = new SelectiveRequestBuffering(filtersSource);
    pipeline.addLast("inflater", buffering.new Decompressor());
    pipeline.addLast("aggregator", buffering.new Aggregator(numberOfBytesToBuffer));
  }

  private boolean decide(HttpRequest request) {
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
    Decompressor() {
      super(false, 0);
    }

    @Override
    public boolean acceptInboundMessage(Object msg) throws Exception {
      if (!super.acceptInboundMessage(msg)) {
        return false;
      }
      if (msg instanceof HttpRequest) {
        return decide((HttpRequest) msg);
      }
      return !(msg instanceof HttpContent) || bufferingCurrentRequest;
    }
  }

  /**
   * Aggregates only the requests that are buffered. Content of a request that was not accepted is
   * passed through as well, since {@link io.netty.handler.codec.MessageAggregator} only accepts
   * content messages while it is aggregating.
   */
  final class Aggregator extends HttpObjectAggregator {
    Aggregator(int maxContentLength) {
      super(maxContentLength);
    }

    @Override
    public boolean acceptInboundMessage(Object msg) throws Exception {
      if (msg instanceof HttpRequest && !bufferingCurrentRequest) {
        return false;
      }
      return super.acceptInboundMessage(msg);
    }
  }
}
