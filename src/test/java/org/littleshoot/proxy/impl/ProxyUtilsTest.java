package org.littleshoot.proxy.impl;

import static io.netty.handler.codec.http.HttpHeaderNames.ACCEPT_ENCODING;
import static io.netty.handler.codec.http.HttpHeaderNames.TRANSFER_ENCODING;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpResponseStatus.SWITCHING_PROTOCOLS;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.littleshoot.proxy.impl.ProxyUtils.parseHostAndPort;
import static org.littleshoot.proxy.impl.ProxyUtils.stripHost;

import io.netty.handler.codec.http.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** Test for proxy utilities. */
@SuppressWarnings("deprecation")
public final class ProxyUtilsTest {

  @ParameterizedTest
  @CsvSource({
    "[::1]:8080, ::1, 8080",
    "[2001:db8::1]:3128, 2001:db8::1, 3128",
    "127.0.0.1:8080, 127.0.0.1, 8080",
    "0.0.0.0:0, 0.0.0.0, 0",
    "localhost:8080, localhost, 8080",
    ":8080, '', 8080"
  })
  void testResolveSocketAddress(String address, String host, int port) throws UnknownHostException {
    InetSocketAddress resolved = ProxyUtils.resolveSocketAddress(address);
    assertThat(resolved.getAddress()).isEqualTo(InetAddress.getByName(host));
    assertThat(resolved.getPort()).isEqualTo(port);
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = "   ")
  void testResolveBlankSocketAddress(String address) {
    assertThat(ProxyUtils.resolveSocketAddress(address)).isNull();
  }

  @Test
  public void testParseHostAndPortWithoutPath() {
    assertThat(parseHostAndPort("http://example.org?lang=vi")).isEqualTo("example.org");
    assertThat(parseHostAndPort("http://example.org:8080?next=/a")).isEqualTo("example.org:8080");
    assertThat(parseHostAndPort("https://example.org?lang=vi")).isEqualTo("example.org");
    assertThat(parseHostAndPort("ws://example.org?lang=vi")).isEqualTo("example.org");
    assertThat(parseHostAndPort("http://example.org#x")).isEqualTo("example.org");
    assertThat(parseHostAndPort("http://example.org:8080#/a")).isEqualTo("example.org:8080");
  }

  @Test
  public void testParseHostAndPortWithUserInfo() {
    assertThat(parseHostAndPort("http://user@host/path")).isEqualTo("host");
    assertThat(parseHostAndPort("http://user:pass@host:8080?x")).isEqualTo("host:8080");
    assertThat(parseHostAndPort("http://user@[::1]:80/")).isEqualTo("[::1]:80");
    assertThat(parseHostAndPort("http://a.com/p?m=x@y")).isEqualTo("a.com");
  }

  @Test
  public void testStripHostWithoutPath() {
    assertThat(stripHost("http://example.org?lang=vi")).isEqualTo("/?lang=vi");
    assertThat(stripHost("http://example.org?next=/a")).isEqualTo("/?next=/a");
    assertThat(stripHost("https://example.org?lang=vi")).isEqualTo("/?lang=vi");
    assertThat(stripHost("ws://example.org?lang=vi")).isEqualTo("/?lang=vi");
    assertThat(stripHost("wss://example.org?lang=vi")).isEqualTo("/?lang=vi");
    assertThat(stripHost("http://example.org:8080?x")).isEqualTo("/?x");
    assertThat(stripHost("http://example.org?")).isEqualTo("/?");
    assertThat(stripHost("http://user@host?x")).isEqualTo("/?x");
    assertThat(stripHost("http://example.org#x")).isEqualTo("/");
  }

  @Test
  public void testStripHost() {
    assertThat(stripHost("http://a.com")).isEqualTo("/");
    assertThat(stripHost("http://a.com/p?q=/x")).isEqualTo("/p?q=/x");
    assertThat(stripHost("/p?q=1")).isEqualTo("/p?q=1");
  }

  @Test
  public void testStripHostWithFragment() {
    assertThat(stripHost("http://h?a=1#x")).isEqualTo("/?a=1");
    assertThat(stripHost("http://h/p#x")).isEqualTo("/p");
    assertThat(stripHost("http://h/p?q=1#x")).isEqualTo("/p?q=1");
    assertThat(stripHost("http://h?#x")).isEqualTo("/?");
    assertThat(stripHost("http://h/p%23x")).isEqualTo("/p%23x");
  }

  @Test
  public void testParseHostAndPort() {
    assertThat(parseHostAndPort("/p?q=1")).isEmpty();
    assertThat(parseHostAndPort("a.com:443")).isEqualTo("a.com:443");
    assertThat(parseHostAndPort("http://www.test.com:80/test")).isEqualTo("www.test.com:80");
    assertThat(parseHostAndPort("https://www.test.com:80/test")).isEqualTo("www.test.com:80");
    assertThat(parseHostAndPort("https://www.test.com:443/test")).isEqualTo("www.test.com:443");
    assertThat(parseHostAndPort("www.test.com:80/test")).isEqualTo("www.test.com:80");
    assertThat(parseHostAndPort("http://www.test.com")).isEqualTo("www.test.com");
    assertThat(parseHostAndPort("www.test.com")).isEqualTo("www.test.com");
    assertThat(parseHostAndPort("httpbin.org:443/get")).isEqualTo("httpbin.org:443");
    assertThat(parseHostAndPort("")).isEqualTo("");
    assertThat(parseHostAndPort("invalid")).isEqualTo("invalid");
    assertThat(parseHostAndPort("invalid://")).isEqualTo("invalid:");
  }

  @Test
  public void testAddNewViaHeader() {
    HttpMessage httpMessage = new DefaultFullHttpRequest(HTTP_1_1, HttpMethod.GET, "/endpoint");
    ProxyUtils.addVia(httpMessage, "hostname");

    List<String> viaHeaders = httpMessage.headers().getAll(HttpHeaderNames.VIA);
    assertThat(viaHeaders).containsExactly("1.1 hostname");
  }

  @Test
  public void testGetHeaderValuesWhenHeadersAreEmpty() {
    DefaultHttpMessage message = new DefaultHttpResponse(HTTP_1_1, OK);
    List<String> commaSeparatedHeaders =
        ProxyUtils.getAllCommaSeparatedHeaderValues(TRANSFER_ENCODING, message);
    assertThat(commaSeparatedHeaders).isEmpty();
  }

  @Test
  public void testGetHeaderValuesWhenTwoHeadersWithNoValuesArePresent() {
    DefaultHttpMessage message = new DefaultHttpResponse(HTTP_1_1, OK);
    message.headers().add(TRANSFER_ENCODING, "");
    message.headers().add(TRANSFER_ENCODING, "");
    List<String> commaSeparatedHeaders =
        ProxyUtils.getAllCommaSeparatedHeaderValues(TRANSFER_ENCODING, message);
    assertThat(commaSeparatedHeaders).isEmpty();
  }

  @Test
  public void testGetHeaderValuesWhenSingleHeaderValueIsPresent() {
    DefaultHttpMessage message = new DefaultHttpResponse(HTTP_1_1, OK);
    message.headers().add(TRANSFER_ENCODING, "chunked");
    List<String> commaSeparatedHeaders =
        ProxyUtils.getAllCommaSeparatedHeaderValues(TRANSFER_ENCODING, message);
    assertThat(commaSeparatedHeaders).containsExactly("chunked");
  }

  @Test
  public void testGetHeaderValuesWhenSingleHeaderValueWithExtraSpacesIsPresent() {
    DefaultHttpMessage message = new DefaultHttpResponse(HTTP_1_1, OK, false);
    message.headers().add(TRANSFER_ENCODING, " chunked  , ");
    List<String> commaSeparatedHeaders =
        ProxyUtils.getAllCommaSeparatedHeaderValues(TRANSFER_ENCODING, message);
    assertThat(commaSeparatedHeaders).containsExactly("chunked");
  }

  @Test
  public void testGetHeaderValuesWhenTwoCommaSeparatedValuesInOneHeaderLineArePresent() {
    DefaultHttpMessage message = new DefaultHttpResponse(HTTP_1_1, OK);
    message.headers().add(TRANSFER_ENCODING, "compress, gzip");
    List<String> commaSeparatedHeaders =
        ProxyUtils.getAllCommaSeparatedHeaderValues(TRANSFER_ENCODING, message);
    assertThat(commaSeparatedHeaders).containsExactly("compress", "gzip");
  }

  @Test
  public void
      testGetHeaderValuesWhenTwoCommaSeparatedValuesInOneHeaderLineWithSpuriousCommaAndSpaceArePresent() {
    // two comma-separated values in one header line with a spurious ',' and space. see RFC 7230
    // section 7
    // for information on empty list items (not all of which are valid header-values).
    DefaultHttpMessage message = new DefaultHttpResponse(HTTP_1_1, OK);
    message.headers().add(TRANSFER_ENCODING, "compress, gzip, ,");
    List<String> commaSeparatedHeaders =
        ProxyUtils.getAllCommaSeparatedHeaderValues(TRANSFER_ENCODING, message);
    assertThat(commaSeparatedHeaders).containsExactly("compress", "gzip");
  }

  @Test
  public void testGetHeaderValuesWhenTwoValuesInTwoSeparateHeaderLinesArePresent() {
    DefaultHttpMessage message = new DefaultHttpResponse(HTTP_1_1, OK);
    message.headers().add(TRANSFER_ENCODING, "gzip");
    message.headers().add(TRANSFER_ENCODING, "chunked");
    List<String> commaSeparatedHeaders =
        ProxyUtils.getAllCommaSeparatedHeaderValues(TRANSFER_ENCODING, message);
    assertThat(commaSeparatedHeaders).containsExactly("gzip", "chunked");
  }

  @Test
  public void
      testGetHeaderValuesWhenMultipleCommaSeparatedValuesInTwoSeparateHeaderLinesArePresent() {
    DefaultHttpMessage message = new DefaultHttpResponse(HTTP_1_1, OK);
    message.headers().add(TRANSFER_ENCODING, "gzip, compress");
    message.headers().add(TRANSFER_ENCODING, "deflate, gzip");
    List<String> commaSeparatedHeaders =
        ProxyUtils.getAllCommaSeparatedHeaderValues(TRANSFER_ENCODING, message);
    assertThat(commaSeparatedHeaders).containsExactly("gzip", "compress", "deflate", "gzip");
  }

  @Test
  public void
      testGetHeaderValuesWhenMultipleCommaSeparatedValuesInMultipleSeparateHeaderLinesArePresent() {
    // multiple comma-separated values in multiple header lines with spurious spaces, commas,
    // and tabs (horizontal tabs are defined as optional whitespace in RFC 7230 section 3.2.3)
    DefaultHttpMessage message = new DefaultHttpResponse(HTTP_1_1, OK, false);
    message.headers().add(TRANSFER_ENCODING, " gzip,compress,");
    message.headers().add(TRANSFER_ENCODING, "\tdeflate\t,  gzip, ");
    message.headers().add(TRANSFER_ENCODING, ",gzip,,deflate,\t, ,");
    List<String> commaSeparatedHeaders =
        ProxyUtils.getAllCommaSeparatedHeaderValues(TRANSFER_ENCODING, message);
    assertThat(commaSeparatedHeaders)
        .containsExactly("gzip", "compress", "deflate", "gzip", "gzip", "deflate");
  }

  @Test
  public void testIsResponseSelfTerminating() {
    HttpResponse httpResponse;
    boolean isResponseSelfTerminating;

    // test cases from the scenarios listed in RFC 2616, section 4.4
    // #1: 1.Any response message which "MUST NOT" include a message-body (such as the 1xx, 204, and
    // 304 responses and any response to a HEAD request) is always terminated by the first empty
    // line after the header fields, regardless of the entity-header fields present in the message.
    httpResponse = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.CONTINUE);
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    httpResponse = new DefaultHttpResponse(HTTP_1_1, SWITCHING_PROTOCOLS);
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    httpResponse = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.NO_CONTENT);
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    httpResponse = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.RESET_CONTENT);
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    httpResponse = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.NOT_MODIFIED);
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    // #2: 2.If a Transfer-Encoding header field (section 14.41) is present and has any value other
    // than "identity", then the transfer-length is defined by use of the "chunked" transfer-coding
    // (section 3.6), unless the message is terminated by closing the connection.
    httpResponse = new DefaultHttpResponse(HTTP_1_1, OK);
    httpResponse.headers().add(TRANSFER_ENCODING, "chunked");
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    httpResponse = new DefaultHttpResponse(HTTP_1_1, OK);
    httpResponse.headers().add(TRANSFER_ENCODING, "gzip, chunked");
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    // chunked encoding is not last, so not self terminating
    httpResponse = new DefaultHttpResponse(HTTP_1_1, OK);
    httpResponse.headers().add(TRANSFER_ENCODING, "chunked, gzip");
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isFalse();

    // four encodings on two lines, chunked is not last, so not self terminating
    httpResponse = new DefaultHttpResponse(HTTP_1_1, OK);
    httpResponse.headers().add(TRANSFER_ENCODING, "gzip, chunked");
    httpResponse.headers().add(TRANSFER_ENCODING, "deflate, gzip");
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isFalse();

    // three encodings on two lines, chunked is last, so self terminating
    httpResponse = new DefaultHttpResponse(HTTP_1_1, OK);
    httpResponse.headers().add(TRANSFER_ENCODING, "gzip");
    httpResponse.headers().add(TRANSFER_ENCODING, "deflate,chunked");
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    // #3: 3.If a Content-Length header field (section 14.13) is present, its decimal value in
    // OCTETs represents both the entity-length and the transfer-length.
    httpResponse = new DefaultHttpResponse(HTTP_1_1, OK);
    httpResponse.headers().add(HttpHeaderNames.CONTENT_LENGTH, "15");
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    // continuing #3: If a message is received with both a Transfer-Encoding header field and a
    // Content-Length header field, the latter MUST be ignored.

    // chunked is last Transfer-Encoding, so message is self-terminating
    httpResponse = new DefaultHttpResponse(HTTP_1_1, OK);
    httpResponse.headers().add(TRANSFER_ENCODING, "gzip, chunked");
    httpResponse.headers().add(HttpHeaderNames.CONTENT_LENGTH, "15");
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isTrue();

    // chunked is not last Transfer-Encoding, so message is not self-terminating, since
    // Content-Length is ignored
    httpResponse = new DefaultHttpResponse(HTTP_1_1, OK);
    httpResponse.headers().add(TRANSFER_ENCODING, "gzip");
    httpResponse.headers().add(HttpHeaderNames.CONTENT_LENGTH, "15");
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isFalse();

    // without any of the above conditions, the message should not be self-terminating
    // (multipart/byteranges is ignored, see note in method javadoc)
    httpResponse = new DefaultHttpResponse(HTTP_1_1, OK);
    isResponseSelfTerminating = ProxyUtils.isResponseSelfTerminating(httpResponse);
    assertThat(isResponseSelfTerminating).isFalse();
  }

  @Test
  public void testAddNewViaHeaderToExistingViaHeader() {
    HttpMessage httpMessage = new DefaultFullHttpRequest(HTTP_1_1, HttpMethod.GET, "/endpoint");
    httpMessage.headers().add(HttpHeaderNames.VIA, "1.1 otherproxy");
    ProxyUtils.addVia(httpMessage, "hostname");

    List<String> viaHeaders = httpMessage.headers().getAll(HttpHeaderNames.VIA);
    assertThat(viaHeaders).containsExactly("1.1 otherproxy", "1.1 hostname");
  }

  @Test
  @DisplayName("Incorrect header tokens")
  public void testSplitCommaSeparatedHeaderValues_incorrect_header_tokens() {
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues("one")).containsExactly("one");
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues("one,two,three"))
        .containsExactly("one", "two", "three");
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues("one, two, three"))
        .containsExactly("one", "two", "three");
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues(" one,two,  three "))
        .containsExactly("one", "two", "three");
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues("\t\tone ,\t two,  three\t"))
        .containsExactly("one", "two", "three");
  }

  @Test
  @DisplayName("Expected no header tokens")
  public void testSplitCommaSeparatedHeaderValues_expected_no_header_tokens() {
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues("")).isEmpty();
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues(",")).isEmpty();
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues(" ")).isEmpty();
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues("\t")).isEmpty();
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues("  \t  \t  ")).isEmpty();
    assertThat(ProxyUtils.splitCommaSeparatedHeaderValues(" ,  ,\t, ")).isEmpty();
  }

  @Test
  void request_isSwitchingToWebSocketProtocol() {
    HttpRequest request = new DefaultFullHttpRequest(HTTP_1_1, HttpMethod.GET, "/endpoint");
    request.headers().add(HttpHeaderNames.HOST, "echo.websocket.org");
    request.headers().add(HttpHeaderNames.ORIGIN, "https://tests.w");
    request.headers().add(HttpHeaderNames.SEC_WEBSOCKET_EXTENSIONS, "permessage-deflate");
    request.headers().add(HttpHeaderNames.SEC_WEBSOCKET_KEY, "dGhlIHNhbXBsZSBub25jZQ==");
    request.headers().add("Sec-Fetch-Mode", "websocket");
    request.headers().add(HttpHeaderNames.CONNECTION, HttpHeaderNames.UPGRADE);
    request.headers().add(HttpHeaderNames.UPGRADE, "websocket");

    assertThat(ProxyUtils.isSwitchingToWebSocketProtocol(request)).isTrue();
  }

  /** Firefox sends "Connection: keep-alive, Upgrade" in its WebSocket handshake. */
  @Test
  void request_isSwitchingToWebSocketProtocol_withMultipleConnectionTokens() {
    HttpRequest request = new DefaultFullHttpRequest(HTTP_1_1, HttpMethod.GET, "/endpoint");
    request.headers().add(HttpHeaderNames.CONNECTION, "keep-alive, Upgrade");
    request.headers().add(HttpHeaderNames.UPGRADE, "websocket");

    assertThat(ProxyUtils.isSwitchingToWebSocketProtocol(request)).isTrue();
  }

  @Test
  void request_isNotSwitchingToWebSocketProtocol_withoutUpgradeToken() {
    HttpRequest request = new DefaultFullHttpRequest(HTTP_1_1, HttpMethod.GET, "/endpoint");
    request.headers().add(HttpHeaderNames.CONNECTION, "keep-alive");
    request.headers().add(HttpHeaderNames.UPGRADE, "websocket");

    assertThat(ProxyUtils.isSwitchingToWebSocketProtocol(request)).isFalse();
  }

  @Test
  void response_isSwitchingToWebSocketProtocol() {
    HttpResponse response = new DefaultFullHttpResponse(HTTP_1_1, SWITCHING_PROTOCOLS);
    response.headers().add(HttpHeaderNames.UPGRADE, "websocket");
    response.headers().add(HttpHeaderNames.CONNECTION, HttpHeaderNames.UPGRADE);
    response.headers().add(HttpHeaderNames.SEC_WEBSOCKET_ACCEPT, "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");

    assertThat(ProxyUtils.isSwitchingToWebSocketProtocol(response)).isTrue();
  }

  @Test
  void response_isSwitchingToWebSocketProtocol_withMultipleConnectionTokens() {
    HttpResponse response = new DefaultFullHttpResponse(HTTP_1_1, SWITCHING_PROTOCOLS);
    response.headers().add(HttpHeaderNames.UPGRADE, "websocket");
    response.headers().add(HttpHeaderNames.CONNECTION, "keep-alive, Upgrade");

    assertThat(ProxyUtils.isSwitchingToWebSocketProtocol(response)).isTrue();
  }

  /** Verifies that 'sdch' is removed from the 'Accept-Encoding' header list. */
  @Test
  public void testRemoveSdchEncoding() {
    final List<String> emptyList = new ArrayList<>();
    // Various cases where 'sdch' is not present within the accepted
    // encodings list
    assertRemoveSdchEncoding(singletonList(""), emptyList);
    assertRemoveSdchEncoding(singletonList("gzip"), singletonList("gzip"));

    assertRemoveSdchEncoding(
        Arrays.asList("gzip", "deflate", "br"), Arrays.asList("gzip", "deflate", "br"));
    assertRemoveSdchEncoding(
        singletonList("gzip, deflate, br"), singletonList("gzip, deflate, br"));

    // Various cases where 'sdch' is present within the accepted encodings
    // list
    assertRemoveSdchEncoding(singletonList("sdch"), emptyList);
    assertRemoveSdchEncoding(singletonList("SDCH"), emptyList);

    assertRemoveSdchEncoding(Arrays.asList("sdch", "gzip"), singletonList("gzip"));
    assertRemoveSdchEncoding(singletonList("sdch, gzip"), singletonList("gzip"));

    assertRemoveSdchEncoding(
        Arrays.asList("gzip", "sdch", "deflate"), Arrays.asList("gzip", "deflate"));
    assertRemoveSdchEncoding(singletonList("gzip, sdch, deflate"), singletonList("gzip, deflate"));
    assertRemoveSdchEncoding(singletonList("gzip,deflate,sdch"), singletonList("gzip,deflate"));

    assertRemoveSdchEncoding(
        Arrays.asList("gzip", "deflate, sdch", "br"), Arrays.asList("gzip", "deflate", "br"));
  }

  /**
   * Helper method that asserts that 'sdch' is removed from the 'Accept-Encoding' header.
   *
   * @param inputEncodings The input list that maps to the values of the 'Accept-Encoding' header
   *     that should be used as the basis for the assertion check.
   * @param expectedEncodings The list containing the expected values of the 'Accept-Encoding'
   *     header after the 'sdch' encoding is removed.
   */
  private void assertRemoveSdchEncoding(
      List<String> inputEncodings, List<String> expectedEncodings) {
    HttpHeaders headers = new DefaultHttpHeaders();

    for (String encoding : inputEncodings) {
      headers.add(HttpHeaderNames.ACCEPT_ENCODING, encoding);
    }

    ProxyUtils.removeSdchEncoding(headers);
    assertThat(headers.getAll(ACCEPT_ENCODING)).isEqualTo(expectedEncodings);
  }
}
