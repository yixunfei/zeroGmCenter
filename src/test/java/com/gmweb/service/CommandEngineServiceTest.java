package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.*;
import java.util.*;
import org.junit.jupiter.api.*;

class CommandEngineServiceTest {
  private final CommandDefinitionRepository definitions = mock(CommandDefinitionRepository.class);
  private final OperationTaskRepository tasks = mock(OperationTaskRepository.class);
  private final IdempotencyRecordRepository records = mock(IdempotencyRecordRepository.class);
  private final OperationPreviewService preview = mock(OperationPreviewService.class);
  private final OperationExecutorRegistry executors = mock(OperationExecutorRegistry.class);
  private final ObjectMapper mapper = new ObjectMapper();
  private final CommandEngineService service =
      new CommandEngineService(
          definitions,
          tasks,
          mock(CommandTaskTransitions.class),
          mock(CommandTaskAccess.class),
          mock(CommandTaskAttachments.class),
          mock(WorkflowCommandGate.class),
          records,
          preview,
          executors,
          mock(ConnectorEndpointResolver.class),
          new SchemaValidationService(mapper),
          mock(AuthorizationService.class),
          mock(AuditService.class),
          mock(MetricsService.class),
          mapper);
  private final CommandDefinition definition = new CommandDefinition();

  @BeforeEach
  void setup() {
    TenantContext.set(2L);
    definition.setCommandKey("grant");
    definition.setExecutorKind("OPERATION");
    definition.setStatus("PUBLISHED");
    definition.setRiskLevel("HIGH");
    definition.setIdempotent(true);
    definition.setApprovalRequired(true);
    definition.setInputSchemaJson("{\"type\":\"object\"}");
    when(definitions.findByTenantIdAndCommandKey(2L, "grant")).thenReturn(Optional.of(definition));
    when(definitions.save(any())).thenAnswer(i -> i.getArgument(0));
    when(tasks.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
    when(preview.preview(eq(definition), any()))
        .thenReturn(Map.of("valid", true, "targetCount", 1));
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void directSubmissionRecordsIdempotencyAndCanonicalizesNestedPayloads() {
    when(records.save(any()))
        .thenAnswer(
            i -> {
              IdempotencyRecord record = i.getArgument(0);
              when(records.findByTenantIdAndIdempotencyKey(2L, "2:key"))
                  .thenReturn(Optional.of(record));
              return record;
            });
    Map<String, Object> nested = new LinkedHashMap<>();
    nested.put("b", 2);
    nested.put("a", 1);
    OperationTask first = service.submit("grant", Map.of("nested", nested), "key", true, "alice");
    when(tasks.findByTenantIdAndOperationId(2L, first.getOperationId()))
        .thenReturn(Optional.of(first));
    Map<String, Object> reordered = new LinkedHashMap<>();
    reordered.put("a", 1);
    reordered.put("b", 2);
    assertThat(service.submit("grant", Map.of("nested", reordered), "key", true, "alice"))
        .isSameAs(first);
    verify(tasks, times(1)).saveAndFlush(any());
    TenantContext.setGame(3L);
    assertThatThrownBy(
            () -> service.submit("grant", Map.of("nested", nested), "key", true, "alice"))
        .hasMessageContaining("different request");
  }

  @Test
  void invalidPreviewNeverCreatesAnApprovableOrRetryableTask() {
    when(preview.preview(eq(definition), any()))
        .thenReturn(Map.of("valid", false, "errors", List.of("missing player")));
    assertThatThrownBy(() -> service.submit("grant", Map.of(), "key", true, "alice"))
        .hasMessageContaining("Preview validation failed");
    verifyNoInteractions(tasks);
    verify(records, never()).save(any());
  }

  @Test
  void inputSchemaIsValidatedBeforeApproval() {
    definition.setInputSchemaJson("{\"type\":\"object\",\"required\":[\"itemId\"]}");
    assertThatThrownBy(() -> service.submit("grant", Map.of(), "key", true, "alice"))
        .hasMessageContaining("Invalid command input");
    verify(tasks, never()).saveAndFlush(any());
  }

  @Test
  void highRiskDefinitionCannotDisableIdempotency() {
    when(executors.supports("REMOTE")).thenReturn(true);
    assertThat(
            service
                .saveDefinition(
                    Map.of("commandKey", "grant", "riskLevel", "HIGH", "idempotent", false),
                    "alice")
                .isIdempotent())
        .isTrue();
  }

}
