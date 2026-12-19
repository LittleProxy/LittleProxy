package org.littleshoot.proxy;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Factory for {@link HttpFilters}. */
@NullMarked
public interface HttpFiltersSource {
  /**
   * Return an {@link HttpFilters} object for this request if and only if we want to filter the
   * request and/or its responses.
   */
  @Nullable HttpFilters filterRequest(
      @NonNull HttpRequest originalRequest, @Nullable ChannelHandlerContext ctx);

  /**
   * Indicate how many (if any) bytes to buffer for incoming {@link HttpRequest}s. A value of 0 or
   * less indicates that no buffering should happen and that messages will be passed to the {@link
   * HttpFilters} request filtering methods chunk by chunk. A positive value will cause LittleProxy
   * to try to create a {@link FullHttpRequest} using the data received from the client, with its
   * content already decompressed (in case the client was compressing it). If the request size
   * exceeds the maximum buffer size, the request will fail.
   */
  int getMaximumRequestBufferSizeInBytes();

  /**
   * Decide whether the given incoming request should be buffered. Only consulted when {@link
   * #getMaximumRequestBufferSizeInBytes()} returns a positive value.
   *
   * <p>Returning {@code true} (the default) makes LittleProxy aggregate the request into a {@link
   * FullHttpRequest} with its content decompressed, subject to {@link
   * #getMaximumRequestBufferSizeInBytes()}. Returning {@code false} lets this request pass through
   * unbuffered and unmodified, exactly as if buffering was disabled: the {@link HttpFilters}
   * request filtering methods receive it chunk by chunk, and it is not subject to the maximum
   * buffer size.
   *
   * <p>This allows, for example, to buffer (and possibly short-circuit) small requests to one
   * particular host, while streaming all other requests (e.g. large uploads) through the proxy.
   *
   * <p>Called once per request, on the client channel's event loop, before {@link
   * #filterRequest(HttpRequest, ChannelHandlerContext)}. The request has not been modified by any
   * filters yet and must not be modified here.
   *
   * @param request the incoming request (without content)
   * @return whether to buffer this request
   */
  default boolean shouldBufferRequest(@NonNull HttpRequest request) {
    return true;
  }

  /**
   * Indicate how many (if any) bytes to buffer for incoming {@link HttpResponse}s. A value of 0 or
   * less indicates that no buffering should happen and that messages will be passed to the {@link
   * HttpFilters} response filtering methods chunk by chunk. A positive value will cause LittleProxy
   * to try to create a {@link FullHttpResponse} using the data received from the server, with its
   * content already decompressed (in case the server was compressing it). If the response size
   * exceeds the maximum buffer size, the response will fail.
   */
  int getMaximumResponseBufferSizeInBytes();
}
