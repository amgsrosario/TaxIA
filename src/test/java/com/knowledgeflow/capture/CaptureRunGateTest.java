package com.knowledgeflow.capture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.knowledgeflow.ingestion.atfaq.AtFaqImportService;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

class CaptureRunGateTest {

    @Test
    void exclusaoPorOrganizacaoNoMesmoProcesso() throws Exception {
        JdbcDataSource h2 = new JdbcDataSource(); // não PostgreSQL: só o bloqueio do processo
        h2.setURL("jdbc:h2:mem:gate;DB_CLOSE_DELAY=-1");
        CaptureRunGate gate = new CaptureRunGate(mock(AtFaqImportService.class), h2);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread t = new Thread(() -> gate.exclusive(a, () -> {
            inside.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "a";
        }));
        t.start();
        assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(gate.exclusive(a, () -> "a2")).isEmpty();            // mesma organização: recusada
        assertThat(gate.exclusive(b, () -> "b")).isEqualTo(Optional.of("b")); // outra organização: não bloqueia
        release.countDown();
        t.join();
        assertThat(gate.exclusive(a, () -> "a3")).isEqualTo(Optional.of("a3"));
    }

    @Test
    void fonteRealSoNaOrganizacaoDedicada() {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:gate2;DB_CLOSE_DELAY=-1");
        UUID real = UUID.randomUUID();
        CaptureProperties p = new CaptureProperties(CaptureProperties.SourceMode.REAL, null, null, null, real);
        CaptureRunGate gate = new CaptureRunGate(mock(AtFaqImportService.class), h2, p);
        assertThat(gate.exclusive(real, () -> "ok")).isEqualTo(Optional.of("ok"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gate.exclusive(UUID.randomUUID(), () -> "x"))
                .isInstanceOf(com.knowledgeflow.common.error.BusinessException.class)
                .hasMessageContaining("organização dedicada");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new CaptureRunGate(mock(AtFaqImportService.class), h2,
                new CaptureProperties(CaptureProperties.SourceMode.REAL, null, null, null, null)))
                .isInstanceOf(IllegalStateException.class);
    }
}
