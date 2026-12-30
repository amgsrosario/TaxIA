-- KF-DEMO-01 — constituição do envelope autorizado (dono da base, uma única vez, depois de kf-demo-01-finance.sql).
-- Envelope global de 40 USD, limite rígido (ordem do Executivo de 29/12/2026). A aplicação verifica, em cada operação,
-- a base, o envelope e este tecto exacto (knowledgeflow.ai.spend.cap-usd).
--
-- Preço: depois de escrito, é imutável (um preço novo exige um modelo/envelope novo).

INSERT INTO fin.envelope (id, cap_usd, max_requests, max_input_tokens, max_output_tokens, safety_margin_usd,
                          max_in_flight)
VALUES ('KF-DEMO-01', 40.00, 4000, 60000, 2048, 2.00, 4);

-- Confirmado em 29/12/2026 nas páginas oficiais do fornecedor (platform.claude.com/docs/en/about-claude/pricing e
-- .../models/overview): Haiku 4.5, 1 USD/MTok entrada, 5 USD/MTok saída, janela de contexto 200K. Sem ferramentas,
-- cache, lotes nem pesquisa, não há outros elementos facturáveis; o parâmetro inference_geo não se aplica a
-- modelos anteriores ao 4.6.
-- Pior caso por tentativa: 200 000 × 1 + 2 048 × 5 por milhão = 0,21024 USD; 4 em simultâneo = 0,84096 < margem 2.
INSERT INTO fin.price (provider, model, input_usd_per_mtok, output_usd_per_mtok, context_window_tokens, source)
VALUES ('anthropic', 'claude-haiku-4-5-20251001', 1.000000, 5.000000, 200000,
        'platform.claude.com pricing + models overview, consultados em 2026-12-29');
