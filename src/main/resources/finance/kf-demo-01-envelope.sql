-- KF-DEMO-01 — constituição do envelope autorizado (dono da base, uma única vez, depois de kf-demo-01-finance.sql).
-- Envelope global de 40 USD, limite rígido (ordem do Executivo de 29/12/2026). A aplicação verifica, em cada operação,
-- a base, o envelope e este tecto exacto (knowledgeflow.ai.spend.cap-usd).
--
-- Preço: a confirmar contra a tabela pública do fornecedor no dia da constituição; um preço errado para baixo
-- subestima as reservas. Depois de escrito, é imutável (um preço novo exige um modelo/envelope novo).

INSERT INTO fin.envelope (id, cap_usd, max_requests, max_input_tokens, max_output_tokens, safety_margin_usd,
                          max_in_flight)
VALUES ('KF-DEMO-01', 40.00, 4000, 60000, 2048, 2.00, 4);

INSERT INTO fin.price (provider, model, input_usd_per_mtok, output_usd_per_mtok, source)
VALUES ('anthropic', 'claude-haiku-4-5-20251001', 1.000000, 5.000000,
        'tabela de preços do fornecedor (Haiku 4.5: 1 USD/MTok entrada, 5 USD/MTok saída); confirmar na constituição');
