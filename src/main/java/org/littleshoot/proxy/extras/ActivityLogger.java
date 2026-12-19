package org.littleshoot.proxy.extras;

import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import java.net.InetSocketAddress;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.littleshoot.proxy.ActivityTrackerAdapter;
import org.littleshoot.proxy.FlowContext;
import org.littleshoot.proxy.FullFlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** An {@link org.littleshoot.proxy.ActivityTracker} that logs HTTP activity. */
public class ActivityLogger extends ActivityTrackerAdapter {

  private static final Logger LOG = LoggerFactory.getLogger(ActivityLogger.class);
  private static final String DATE_FORMAT_CLF = "dd/MMM/yyyy:HH:mm:ss Z";
  public static final String UTC = "UTC";
  public static final String USER_AGENT = "User-Agent";
  public static final String ISO_8601_PATTERN = "yyyy-MM-dd'T'HH:mm:ss.SSSZ";

  private final LogFormat logFormat;

  private static class TimedRequest {
    final HttpRequest request;
    final long startTime;
    final FlowContext flowContext;

    TimedRequest(HttpRequest request, long startTime, FlowContext flowContext) {
      this.request = request;
      this.startTime = startTime;
      this.flowContext = flowContext;
    }
  }

  /**
   * Pending requests by request identifier. Keyed by identifier (not by flow context, which is
   * shared by every request on a client connection) so overlapping requests on one connection do
   * not overwrite each other's entries.
   */
  private final Map<String, TimedRequest> requestMap = new ConcurrentHashMap<>();

  /**
   * Identifiers of the pending requests of each flow, so a disconnect drops only that flow's
   * entries instead of scanning every pending request of the proxy. The sets are only mutated
   * inside {@link ConcurrentHashMap#compute}-style calls, which lock the entry.
   */
  private final Map<FlowContext, Set<String>> requestIdsByFlow = new ConcurrentHashMap<>();

  public ActivityLogger(LogFormat logFormat) {
    this.logFormat = logFormat;
  }

  @Override
  public void requestReceivedFromClient(
      FlowContext flowContext, HttpRequest httpRequest, String requestId) {
    if (requestId == null) {
      return;
    }
    requestMap.put(
        requestId, new TimedRequest(httpRequest, System.currentTimeMillis(), flowContext));
    requestIdsByFlow.compute(
        flowContext,
        (flow, ids) -> {
          Set<String> result = ids == null ? new HashSet<>() : ids;
          result.add(requestId);
          return result;
        });
  }

  @Override
  public void responseSentToClient(
      FlowContext flowContext, HttpResponse httpResponse, String requestId) {
    if (requestId == null || isInterim(httpResponse)) {
      // An interim 1xx response (e.g. 100 Continue) does not complete the request: keep it
      // pending so the final response is the one that gets logged.
      return;
    }
    TimedRequest timedRequest = requestMap.remove(requestId);
    if (timedRequest == null) {
      return;
    }
    requestIdsByFlow.computeIfPresent(
        timedRequest.flowContext,
        (flow, ids) -> {
          ids.remove(requestId);
          return ids.isEmpty() ? null : ids;
        });

    String logMessage = formatLogEntry(flowContext, timedRequest, httpResponse);
    if (logMessage != null) {
      log(logMessage);
    }
  }

  protected void log(String message) {
    LOG.info(message);
  }

  @Override
  public void clientDisconnected(FlowContext flowContext, javax.net.ssl.SSLSession sslSession) {
    removeRequestsFor(flowContext);
  }

  @Override
  public void connectionTimedOut(FlowContext flowContext) {
    removeRequestsFor(flowContext);
  }

  @Override
  public void connectionExceptionCaught(FlowContext flowContext, Throwable cause) {
    removeRequestsFor(flowContext);
  }

  /** Drops every pending request that belongs to the given flow. */
  private void removeRequestsFor(FlowContext flowContext) {
    Set<String> ids = requestIdsByFlow.remove(flowContext);
    if (ids != null) {
      ids.forEach(requestMap::remove);
    }
  }

  private static boolean isInterim(HttpResponse response) {
    int code = response.status().code();
    return code >= 100 && code < 200 && code != 101;
  }

  private String formatLogEntry(
      FlowContext flowContext, TimedRequest timedInfo, HttpResponse response) {
    HttpRequest request = timedInfo.request;
    long duration = System.currentTimeMillis() - timedInfo.startTime;

    StringBuilder sb = new StringBuilder();
    InetSocketAddress clientAddress = flowContext.getClientAddress();
    String clientIp = clientAddress != null ? clientAddress.getAddress().getHostAddress() : "-";
    ZonedDateTime now = ZonedDateTime.now(ZoneId.of(UTC));

    switch (logFormat) {
      case CLF:
        // host ident authuser [date] "request" status bytes
        sb.append(clientIp).append(" ");
        sb.append("- "); // ident
        sb.append("- "); // authuser
        sb.append("[").append(format(now, DATE_FORMAT_CLF)).append("] ");
        sb.append("\"")
            .append(request.method())
            .append(" ")
            .append(getFullUrl(request))
            .append(" ")
            .append(request.protocolVersion())
            .append("\" ");
        sb.append(response.status().code()).append(" ");
        sb.append(getContentLength(response));
        break;

      case ELF:
        // Extended Log Format (ELF) - actually NCSA Combined Log Format
        // host ident authuser [date] "request" status bytes "referer" "user-agent"
        sb.append(clientIp).append(" ");
        sb.append("- "); // ident
        sb.append("- "); // authuser
        sb.append("[").append(format(now, DATE_FORMAT_CLF)).append("] ");
        sb.append("\"")
            .append(request.method())
            .append(" ")
            .append(getFullUrl(request))
            .append(" ")
            .append(request.protocolVersion())
            .append("\" ");
        sb.append(response.status().code()).append(" ");
        sb.append(getContentLength(response)).append(" ");
        sb.append("\"").append(getHeader(request, "Referer")).append("\" ");
        sb.append("\"").append(getHeader(request, USER_AGENT)).append("\"");
        break;

      case W3C:
        // W3C Extended Log Format (simplified default)
        // date time c-ip cs-method cs-uri-stem sc-status sc-bytes
        // time-taken(optional/unavailable) cs(User-Agent)
        DateTimeFormatter w3cDateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US);
        sb.append(now.format(w3cDateTimeFormatter)).append(" ");
        sb.append(clientIp).append(" ");
        sb.append(request.method()).append(" ");
        sb.append(getFullUrl(request)).append(" ");
        sb.append(response.status().code()).append(" ");
        sb.append(getContentLength(response)).append(" ");
        sb.append("\"").append(getHeader(request, USER_AGENT)).append("\"");
        break;

      case JSON:
        sb.append("{");
        sb.append("\"timestamp\":\"").append(format(now, ISO_8601_PATTERN)).append("\",");
        sb.append("\"client_ip\":\"").append(clientIp).append("\",");
        sb.append("\"method\":\"").append(request.method()).append("\",");
        sb.append("\"uri\":\"").append(escapeJson(getFullUrl(request))).append("\",");
        sb.append("\"protocol\":\"").append(request.protocolVersion()).append("\",");
        sb.append("\"status\":").append(response.status().code()).append(",");
        sb.append("\"bytes\":").append(getContentLength(response)).append(",");
        sb.append("\"duration\":").append(duration).append(",");
        sb.append("\"user_agent\":\"")
            .append(escapeJson(getHeader(request, USER_AGENT)))
            .append("\"");
        sb.append("}");
        break;

      case LTSV:
        // Labeled Tab-Separated Values
        sb.append("time:").append(format(now, ISO_8601_PATTERN)).append("\t");
        sb.append("host:").append(clientIp).append("\t");
        sb.append("method:").append(request.method()).append("\t");
        sb.append("uri:").append(getFullUrl(request)).append("\t");
        sb.append("status:").append(response.status().code()).append("\t");
        sb.append("size:").append(getContentLength(response)).append("\t");
        sb.append("duration:").append(duration).append("\t");
        sb.append("ua:").append(getHeader(request, USER_AGENT));
        break;

      case CSV:
        // Comma-Separated Values: timestamp,host,method,uri,status,bytes,duration,ua
        sb.append("\"").append(format(now, ISO_8601_PATTERN)).append("\",");
        sb.append("\"").append(clientIp).append("\",");
        sb.append("\"").append(request.method()).append("\",");
        sb.append("\"").append(escapeJson(getFullUrl(request))).append("\",");
        sb.append(response.status().code()).append(",");
        sb.append(getContentLength(response)).append(",");
        sb.append(duration).append(",");
        sb.append("\"").append(escapeJson(getHeader(request, USER_AGENT))).append("\"");
        break;

      case SQUID:
        // time elapsed remotehost code/status bytes method URL rfc931
        // peerstatus/peerhost type
        long timestamp = now.toEpochSecond();
        sb.append(timestamp / 1000).append(".").append(timestamp % 1000).append(" ");
        sb.append(duration).append(" "); // elapsed
        sb.append(clientIp).append(" ");
        sb.append("TCP_MISS/").append(response.status().code()).append(" ");
        sb.append(getContentLength(response)).append(" ");
        sb.append(request.method()).append(" ");
        sb.append(getFullUrl(request)).append(" ");
        sb.append("- "); // rfc931
        sb.append("DIRECT/").append(getServerIp(flowContext)).append(" ");
        sb.append(getContentType(response));
        break;

      case HAPROXY:
        // HAProxy HTTP format approximation
        // client_ip:port [date] frontend backend/server Tq Tw Tc Tr Tr_tot status bytes
        // ...
        // simplified: client_ip [date] method uri status bytes duration
        sb.append(clientIp).append(" ");
        sb.append("[").append(format(now, "dd/MMM/yyyy:HH:mm:ss.SSS")).append("] ");
        sb.append("\"")
            .append(request.method())
            .append(" ")
            .append(getFullUrl(request))
            .append(" ")
            .append(request.protocolVersion())
            .append("\" ");
        sb.append(response.status().code()).append(" ");
        sb.append(getContentLength(response)).append(" ");
        sb.append(duration); // duration in ms
        break;
    }

    return sb.toString();
  }

  /**
   * Reconstructs the full URL from the request. If the URI is already absolute (starts with http://
   * or https://), returns it as-is. Otherwise, prepends the Host header to create a complete URL.
   *
   * @param request the HTTP request
   * @return the full URL
   */
  protected String getFullUrl(HttpRequest request) {
    String uri = request.uri();

    // Check if URI is already absolute (contains scheme)
    if (uri.startsWith("http://") || uri.startsWith("https://")) {
      return uri;
    }

    // For CONNECT requests, the URI is just host:port
    if (request.method().name().equals("CONNECT")) {
      return uri;
    }

    // Get host from Host header
    String host = request.headers().get("Host");
    if (host == null || host.isEmpty()) {
      // Fallback: return URI as-is if no Host header
      return uri;
    }

    // Determine scheme (default to http)
    String scheme = "http";

    // Reconstruct full URL
    if (uri.startsWith("/")) {
      return scheme + "://" + host + uri;
    } else {
      return scheme + "://" + host + "/" + uri;
    }
  }

  private String format(ZonedDateTime zonedDateTime, String pattern) {
    DateTimeFormatter dtf = DateTimeFormatter.ofPattern(pattern, Locale.US);
    return zonedDateTime.format(dtf);
  }

  private String getContentLength(HttpResponse response) {
    String len = response.headers().get("Content-Length");
    return len != null ? len : "-";
  }

  private String getHeader(HttpRequest request, String headerName) {
    String val = request.headers().get(headerName);
    return val != null ? val : "-";
  }

  private String getContentType(HttpResponse response) {
    String val = response.headers().get("Content-Type");
    return val != null ? val : "-";
  }

  private String getServerIp(FlowContext context) {
    if (context instanceof FullFlowContext) {
      String hostAndPort = ((FullFlowContext) context).getServerHostAndPort();
      if (hostAndPort != null) {
        // Returns "host:port", we want just the host/ip usually, or stick with
        // host:port?
        // Squid format usually asks for remotehost or peerhost.
        // We will return request host.
        return hostAndPort.split(":")[0];
      }
    }
    return "-";
  }

  private String escapeJson(String s) {
    if (s == null) return "";
    return s.replace("\"", "\\\"").replace("\\", "\\\\");
  }
}
