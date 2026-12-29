package com.knowledgeflow.capture;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CaptureOriginTest {

    @Test
    void origemExplicitaNuncaPresumidaReal() {
        assertThat(CaptureController.origin("http://127.0.0.1:18096/pt/x")).isEqualTo("SIMULADA");
        assertThat(CaptureController.origin("http://localhost:1/pt/x")).isEqualTo("SIMULADA");
        assertThat(CaptureController.origin("https://info.portaldasfinancas.gov.pt/pt/x")).isEqualTo("REAL");
        assertThat(CaptureController.origin("https://outro.example/pt/x")).isEqualTo("DESCONHECIDA");
        assertThat(CaptureController.origin("::nao-e-url")).isEqualTo("DESCONHECIDA");
        assertThat(CaptureController.origin(null)).isEqualTo("DESCONHECIDA");
    }
}
