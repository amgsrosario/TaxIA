package com.knowledgeflow.capture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CaptureSchedulerTest {

    static CaptureProperties props(boolean enabled, int maxRuns) {
        return new CaptureProperties(null, null, new CaptureProperties.Schedule(enabled, Duration.ofHours(1),
                Duration.ofHours(1), 5, 20, maxRuns, UUID.randomUUID(), UUID.randomUUID()), null);
    }

    @Test
    void desligadoPorOmissao() {
        CaptureProperties p = new CaptureProperties(null, null, null, null);
        assertThat(p.schedule().enabled()).isFalse();
        assertThat(p.sourceMode()).isEqualTo(CaptureProperties.SourceMode.SIMULADO);
        CaptureScheduler s = new CaptureScheduler(p, mock(CaptureRunGate.class));
        s.start();
        assertThat(s.status().enabled()).isFalse();
        s.stop();
    }

    @Test
    void ligadoSemOrganizacaoOuIntervaloRecusaArrancar() {
        CaptureProperties p = new CaptureProperties(null, null, new CaptureProperties.Schedule(true, Duration.ZERO,
                null, null, null, 0, null, null), null);
        assertThatThrownBy(() -> new CaptureScheduler(p, mock(CaptureRunGate.class)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void suspensoNaoExecutaERetomadoExecutaComOsLimites() {
        CaptureRunGate gate = mock(CaptureRunGate.class);
        when(gate.collect(any(), any(), any(), any())).thenReturn(Optional.empty());
        CaptureScheduler s = new CaptureScheduler(props(true, 0), gate);
        s.suspend();
        s.tick();
        verify(gate, never()).collect(any(), any(), any(), any());
        s.resume();
        s.tick();
        verify(gate, times(1)).collect(any(), any(), org.mockito.ArgumentMatchers.eq(5),
                org.mockito.ArgumentMatchers.eq(20));
        assertThat(s.status().skippedOverlap()).isEqualTo(1); // outra recolha em curso: não sobrepõe
    }

    @Test
    void limiteDeExecucoes() {
        CaptureRunGate gate = mock(CaptureRunGate.class);
        when(gate.collect(any(), any(), any(), any())).thenThrow(new IllegalStateException("fonte indisponível"));
        CaptureScheduler s = new CaptureScheduler(props(true, 2), gate);
        s.tick();
        s.tick();
        s.tick();
        verify(gate, times(2)).collect(any(), any(), any(), any());
        assertThat(s.status().runsDone()).isEqualTo(2);
        assertThat(s.status().lastOutcome()).contains("limite");
    }
}
