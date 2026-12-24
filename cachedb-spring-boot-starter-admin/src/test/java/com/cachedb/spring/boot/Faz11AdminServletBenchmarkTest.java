package com.reactor.cachedb.spring.boot;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.reactor.cachedb.starter.CacheDatabaseAdminHttpServer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic verification for Faz 11 E4 (CacheDatabaseAdminServlet):
 * - Bounded fail-fast Semaphore returns HTTP 503 under saturation
 * - Empty GET/HEAD requests skip request.getInputStream().readNBytes()
 * - Calls dispatchAuthorized() to avoid duplicate auth header scan
 */
@Timeout(15)
class Faz11AdminServletBenchmarkTest {

    @Test
    void verifiesBoundedConcurrencyGateZeroStreamGetAndSingleAuthCheck() throws Exception {
        CacheDatabaseAdminHttpServer server = mock(CacheDatabaseAdminHttpServer.class);
        when(server.isRequestAuthorized(anyMap())).thenReturn(true);
        when(server.maxRequestBodyBytes()).thenReturn(65_536);
        CacheDatabaseAdminHttpServer.AdminHttpResponse okResp =
                mock(CacheDatabaseAdminHttpServer.AdminHttpResponse.class);
        when(okResp.statusCode()).thenReturn(200);
        when(okResp.headers()).thenReturn(Map.of("Content-Type", List.of("application/json")));
        when(okResp.body()).thenReturn("{\"status\":\"UP\"}".getBytes());
        when(server.dispatchAuthorized(eq("GET"), any(URI.class), any(byte[].class), anyMap()))
                .thenReturn(okResp);

        CacheDatabaseAdminServlet servlet = new CacheDatabaseAdminServlet(server, "/admin");

        // 1. Empty GET skips getInputStream() and calls dispatchAuthorized() once
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
        when(req.getContextPath()).thenReturn("");
        when(req.getRequestURI()).thenReturn("/admin/api/health");
        when(req.getMethod()).thenReturn("GET");
        when(req.getContentLengthLong()).thenReturn(-1L);
        var out = new java.io.ByteArrayOutputStream();
        when(resp.getOutputStream()).thenReturn(new jakarta.servlet.ServletOutputStream() {
            @Override public boolean isReady() { return true; }
            @Override public void setWriteListener(jakarta.servlet.WriteListener l) {}
            @Override public void write(int b) { out.write(b); }
        });

        servlet.service(req, resp);
        verify(resp).setStatus(200);
        verify(req, never()).getInputStream();
        verify(server, times(1)).isRequestAuthorized(anyMap());
        verify(server, times(1)).dispatchAuthorized(eq("GET"), any(), any(), anyMap());
        verify(server, never()).dispatch(any(), any(), any(), any());

        // 2. Saturated concurrencyGate returns HTTP 503 immediately
        var gateField = CacheDatabaseAdminServlet.class.getDeclaredField("concurrencyGate");
        gateField.setAccessible(true);
        Semaphore gate = (Semaphore) gateField.get(servlet);
        gate.acquire(gate.availablePermits());
        try {
            HttpServletResponse satResp = mock(HttpServletResponse.class);
            StringWriter body = new StringWriter();
            when(satResp.getWriter()).thenReturn(new PrintWriter(body));
            servlet.service(req, satResp);
            verify(satResp).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        } finally {
            gate.release(32);
        }

        System.out.printf(Locale.ROOT,
                "[FAZ11-E4-AdminServlet] getInputStreamSkipped=true | singleAuthScan=true | saturated503=verified%n");
    }
}
