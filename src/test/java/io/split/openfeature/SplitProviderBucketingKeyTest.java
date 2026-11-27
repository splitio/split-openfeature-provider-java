package io.split.openfeature;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.MutableContext;
import dev.openfeature.sdk.MutableStructure;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.Value;
import dev.openfeature.sdk.exceptions.TargetingKeyMissingError;
import io.split.client.SplitClient;
import io.split.client.api.Key;
import io.split.client.api.SplitResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatcher;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Reserved {@code bucketingKey} context attribute (Split key = Key(targetingKey, bucketingKey)). */
public class SplitProviderBucketingKeyTest {
  private static final String USER = "user";
  private static final String FLAG = "flag";

  @Mock
  private SplitClient client;
  private SplitProvider provider;
  private ListAppender<ILoggingEvent> logs;
  private Logger providerLogger;

  @BeforeEach
  public void init() {
    MockitoAnnotations.openMocks(this);
    when(client.getTreatmentWithConfig(anyString(), anyString(), anyMap())).thenReturn(new SplitResult("on", null));
    when(client.getTreatmentWithConfig(any(Key.class), anyString(), anyMap())).thenReturn(new SplitResult("on", null));
    provider = new SplitProvider(client);

    providerLogger = (Logger) LoggerFactory.getLogger(SplitProvider.class);
    logs = new ListAppender<>();
    logs.start();
    providerLogger.addAppender(logs);
  }

  @AfterEach
  public void detachAppender() {
    providerLogger.detachAppender(logs);
  }

  /** getTreatmentWithConfig is overloaded (Map / EvaluationOptions): a bare argThat(lambda) is ambiguous. */
  private static Map<String, Object> attrs(ArgumentMatcher<Map<String, Object>> m) {
    return argThat(m);
  }

  private static ArgumentMatcher<Map<String, Object>> noBucketingKey() {
    return m -> !m.containsKey("bucketingKey");
  }

  private static MutableContext ctx(Value bucketingKey) {
    return new MutableContext(USER, new HashMap<>(Map.of("bucketingKey", bucketingKey)));
  }

  private List<ILoggingEvent> warnings() {
    return logs.list.stream().filter(e -> e.getLevel() == Level.WARN).collect(java.util.stream.Collectors.toList());
  }

  @Test
  public void validBucketingKeyEvaluatesWithKey() {
    MutableContext ctx = new MutableContext(USER).add("bucketingKey", "b1").add("plan", "pro");

    ProviderEvaluation<String> result = provider.getStringEvaluation(FLAG, "default", ctx);

    assertEquals("on", result.getValue());
    verify(client).getTreatmentWithConfig(eq(new Key(USER, "b1")), eq(FLAG),
        attrs(m -> !m.containsKey("bucketingKey") && "pro".equals(m.get("plan"))));
    verify(client, never()).getTreatmentWithConfig(anyString(), anyString(), anyMap());
    assertTrue(logs.list.isEmpty());
  }

  @Test
  public void absentBucketingKeyUsesTargetingKey() {
    provider.getStringEvaluation(FLAG, "default", new MutableContext(USER).add("plan", "pro"));

    verify(client).getTreatmentWithConfig(eq(USER), eq(FLAG), attrs(m -> "pro".equals(m.get("plan"))));
    verify(client, never()).getTreatmentWithConfig(any(Key.class), anyString(), anyMap());
    assertTrue(logs.list.isEmpty());
  }

  @Test
  public void nullBucketingKeyUsesTargetingKey() {
    provider.getStringEvaluation(FLAG, "default", ctx(new Value()));

    verify(client).getTreatmentWithConfig(eq(USER), eq(FLAG), attrs(noBucketingKey()));
    verify(client, never()).getTreatmentWithConfig(any(Key.class), anyString(), anyMap());
    assertTrue(logs.list.isEmpty());
  }

  static Stream<Arguments> invalidBucketingKeys() {
    return Stream.of(
        Arguments.of(new Value(""), "blank", ""),
        Arguments.of(new Value("   "), "blank", "   "),
        Arguments.of(new Value(1), "not a string", "1"),
        Arguments.of(new Value(true), "not a string", "true"),
        Arguments.of(new Value(new MutableStructure().add("x", 1)), "not a string", "x"),
        Arguments.of(new Value(List.of(new Value("secret-list-item"))), "not a string", "secret-list-item"));
  }

  @ParameterizedTest
  @MethodSource("invalidBucketingKeys")
  public void invalidBucketingKeyIsIgnoredWithOneWarning(Value bucketingKey, String reason, String raw) {
    ProviderEvaluation<String> result = provider.getStringEvaluation(FLAG, "default", ctx(bucketingKey));

    assertEquals("on", result.getValue());
    assertNull(result.getErrorCode());
    verify(client).getTreatmentWithConfig(eq(USER), eq(FLAG), attrs(noBucketingKey()));
    verify(client, never()).getTreatmentWithConfig(any(Key.class), anyString(), anyMap());

    List<ILoggingEvent> warnings = warnings();
    assertEquals(1, warnings.size());
    String message = warnings.get(0).getFormattedMessage();
    assertTrue(message.contains("bucketingKey") && message.contains(reason), message);
    if (!raw.isBlank()) assertFalse(message.contains(raw), "warning must not contain the value: " + message);
  }

  @Test
  public void overLengthBucketingKeyIsPassedToTheSdk() {
    String longKey = "b".repeat(251);
    when(client.getTreatmentWithConfig(eq(new Key(USER, longKey)), eq(FLAG), anyMap()))
        .thenReturn(new SplitResult("control", null));

    ProviderEvaluation<String> result = provider.getStringEvaluation(FLAG, "default", ctx(new Value(longKey)));

    verify(client).getTreatmentWithConfig(eq(new Key(USER, longKey)), eq(FLAG), attrs(noBucketingKey()));
    assertEquals("default", result.getValue());
    assertEquals(ErrorCode.FLAG_NOT_FOUND, result.getErrorCode());
  }

  @Test
  public void onlyTheExactNameIsReserved() {
    MutableContext ctx = new MutableContext(USER).add("BucketingKey", "x").add("bucketing_key", "y");

    provider.getStringEvaluation(FLAG, "default", ctx);

    verify(client).getTreatmentWithConfig(eq(USER), eq(FLAG),
        attrs(m -> "x".equals(m.get("BucketingKey")) && "y".equals(m.get("bucketing_key"))));
  }

  @Test
  public void bucketingKeyIsTrimmed() {
    provider.getStringEvaluation(FLAG, "default", ctx(new Value(" b1 ")));

    verify(client).getTreatmentWithConfig(eq(new Key(USER, "b1")), eq(FLAG), attrs(noBucketingKey()));
    assertTrue(logs.list.isEmpty());
  }

  @Test
  public void bucketingKeyWithoutTargetingKeyThrows() {
    MutableContext noKey = new MutableContext().add("bucketingKey", "b1");
    MutableContext emptyKey = new MutableContext("").add("bucketingKey", "b1");

    assertThrows(TargetingKeyMissingError.class, () -> provider.getStringEvaluation(FLAG, "default", noKey));
    assertThrows(TargetingKeyMissingError.class, () -> provider.getStringEvaluation(FLAG, "default", emptyKey));
    verify(client, never()).getTreatmentWithConfig(any(Key.class), anyString(), anyMap());
    verify(client, never()).getTreatmentWithConfig(anyString(), anyString(), anyMap());
  }

  @Test
  public void trackIgnoresBucketingKey() {
    MutableContext ctx = new MutableContext(USER).add("trafficType", "user").add("bucketingKey", "b1");

    provider.track("evt", ctx, null);

    verify(client).track(eq(USER), eq("user"), eq("evt"), eq(0.0), attrs(Map::isEmpty));
  }
}
