package org.littleshoot.proxy.impl;

import io.netty.handler.codec.http.HttpRequest;
import org.jspecify.annotations.Nullable;
import org.littleshoot.proxy.HttpFilters;

/**
 * Tracks a pending request and its associated client connection and filters for HTTP pipelining.
 */
public class PendingRequest {
  private final ClientToProxyConnection clientConnection;
  private final HttpRequest request;
  private final HttpFilters filters;
  @Nullable private final String requestId;
  private final long timestamp;

  public PendingRequest(
      ClientToProxyConnection clientConnection, HttpRequest request, HttpFilters filters) {
    this(clientConnection, request, filters, null);
  }

  /**
   * @param requestId the identifier reported to {@link org.littleshoot.proxy.ActivityTracker}s for
   *     this request, or null when no tracker is registered
   */
  public PendingRequest(
      ClientToProxyConnection clientConnection,
      HttpRequest request,
      HttpFilters filters,
      @Nullable String requestId) {
    this.clientConnection = clientConnection;
    this.request = request;
    this.filters = filters;
    this.requestId = requestId;
    this.timestamp = System.currentTimeMillis();
  }

  public ClientToProxyConnection getClientConnection() {
    return clientConnection;
  }

  public HttpRequest getRequest() {
    return request;
  }

  public HttpFilters getFilters() {
    return filters;
  }

  @Nullable
  public String getRequestId() {
    return requestId;
  }

  public long getTimestamp() {
    return timestamp;
  }
}
