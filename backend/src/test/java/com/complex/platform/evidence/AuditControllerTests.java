package com.complex.platform.evidence;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class AuditControllerTests {

    private final AuditEventService service = mock(AuditEventService.class);
    private final AuthorizationService authz = mock(AuthorizationService.class);
    private final com.complex.platform.security.ExportFileService exportFiles = mock(com.complex.platform.security.ExportFileService.class);
    private final AuditController controller = new AuditController(service, authz, exportFiles, mock(AuditLabels.class),
            mock(AuditDisplayNames.class), mock(AuditBusinessNames.class));

    @Test
    void queryRequiresViewPermissionAndPassesFilters() {
        when(service.searchOperationEventsPage(any(), any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new PageResponse<>(List.of(), 2, 50, 0L));
        controller.queryOperationEvents("ticket_order", "o_x", "alice", "ticket_refund.approved",
                "2026-06-14T00:00:00Z", null, 2, 50);
        verify(authz).requirePermission("audit.operation_log.view");
        verify(service).searchOperationEventsPage("ticket_order", "o_x", "alice", "ticket_refund.approved",
                Instant.parse("2026-06-14T00:00:00Z"), null, 2, 50, null, null);
    }

    @Test
    void exportRequiresExportPermission() {
        when(exportFiles.create(any(), any(), any(), any(), any()))
                .thenReturn(new com.complex.platform.security.ExportFileService.ExportFile("exp_1", "操作留痕.pdf", new byte[0]));
        controller.exportOperationEvents(null, null, null, null, null, null);
        verify(authz).requirePermission("audit.operation_log.export");
    }

    @Test
    void queryPropagatesPermissionDenied() {
        doThrow(ApiException.forbidden("PERMISSION_DENIED", "denied"))
                .when(authz).requirePermission("audit.operation_log.view");
        assertThatThrownBy(() -> controller.queryOperationEvents(null, null, null, null, null, null, 1, 10))
                .isInstanceOf(ApiException.class);
    }
}
