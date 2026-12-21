package org.littleshoot.proxy.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.Logger;

class ProxyConnectionLoggerTest {

  private final ProxyConnection<?> connection = mock();
  private final Logger slf4j = mock();
  private final ProxyConnectionLogger logger = new ProxyConnectionLogger(connection, slf4j);

  private String logged() {
    List<String> messages = new ArrayList<>();
    when(slf4j.isInfoEnabled()).thenReturn(true);
    doAnswer(
            invocation -> {
              messages.add(invocation.getArgument(0));
              return null;
            })
        .when(slf4j)
        .info(anyString(), any(Object[].class));
    logger.info("hello");
    assertThat(messages).hasSize(1);
    return messages.get(0);
  }

  @Test
  void prefixHasIdSideAndTarget() {
    when(connection.getCurrentState()).thenReturn(ConnectionState.AWAITING_INITIAL);
    when(connection.getId()).thenReturn("abc");
    when(connection.getLogSide()).thenReturn("upstream");
    when(connection.getLogTarget()).thenReturn("example.com:8443");

    assertThat(logged())
        .isEqualTo("(AWAITING_INITIAL) id=abc side=upstream target=example.com:8443: hello");
  }

  @Test
  void targetIsOmittedWhenUnknown() {
    when(connection.getCurrentState()).thenReturn(ConnectionState.AWAITING_INITIAL);
    when(connection.getId()).thenReturn("abc");
    when(connection.getLogSide()).thenReturn("client");

    assertThat(logged()).isEqualTo("(AWAITING_INITIAL) id=abc side=client: hello");
  }

  @ParameterizedTest
  @CsvSource({
    "example.com,example.com",
    "example.com:8080,example.com:8080",
    "user:secret@example.com:8080,example.com:8080",
    "[::1]:8080,[::1]:8080",
    "bad host,unknown",
    "'a\nb',unknown",
  })
  void safeTargetKeepsOnlyHostAndPort(String authority, String expected) {
    assertThat(ProxyConnectionLogger.safeTarget(authority)).isEqualTo(expected);
  }

  @Test
  void safeTargetRejectsOverlongHosts() {
    assertThat(ProxyConnectionLogger.safeTarget("a".repeat(300) + ".test")).isEqualTo("unknown");
    assertThat(ProxyConnectionLogger.safeTarget(null)).isNull();
  }
}
